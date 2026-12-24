package com.example.postfeed.feed.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;

@Slf4j
@Component
public class FeedCache {
    private final StringRedisTemplate redis;
    private final Duration ttl;
    public FeedCache(
            StringRedisTemplate redis,
            @Value("${feed.cache-ttl-seconds:60}") long ttlSeconds
    ){
        this.redis = redis;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }
    private static String zKey(Long userId){
        return "feed:" + userId;
    }
    private static String readyKey(Long userId){
        return "feed:ready:" + userId;
    }
    //redis에 key를 가지고 있고 key가 준비되면 boolean의 true를 반환
    // 즉, key를 쓸 준비가 됐다. redis를 쓴다는 뜻인듯
    public boolean isReady(Long userId){
        return Boolean.TRUE.equals(redis.hasKey(readyKey(userId)));
    }
    // 다시 채우는 메서드이고, DB에서 가져온 id들로 ZEST를 새로 만든다.
    public void rebuild(
            Long userId,
            List<FeedEntry> postIdsNewestFirst){
        // zkey 정보 획득
        String zk = zKey(userId);
        // zkey 초기화? 왜 초기화하지?
        // 답 : 이전 내용에는 삭제된 글이나 언팔로우한 사람의 글이 남아 있을 수 있다.
        // 그대로 ZADD만 하면 이것들이 섞이니까, 지우고 새로 넣는 것.
        redis.delete(zk);
        // 새로운 아이디의 컬렉션에 담긴 수 만큼 순회를 한다.
        if(!postIdsNewestFirst.isEmpty()){
            // 메모리에서 TypedTuple.set으로 변환한다.
            Set<ZSetOperations.TypedTuple<String>> tuples = new HashSet<>(postIdsNewestFirst.size());
            // 튜플에 미리담기
            for(FeedEntry entry : postIdsNewestFirst){
                tuples.add(new DefaultTypedTuple<>(entry.toMember(), (double)entry.score()));
            }
            // 한번에 담아서 네트워크 호출을 많이 줄인다.
            // 이전에는 한번 담을때마다 네트워크 호출 1번이라, 커넥션 풀이 고갈날 위험에 처했었음.
            redis.opsForZSet().add(zk, tuples);
        }
        // ZSET의 수명을 ttl + 60초로 정하는 것입니다.
        // ready 키(ttl)보다 ZSET이 60초 더 오래 살게 해서,
        // ready가 있는데 ZSET이 먼저 사라지는 일을 막습니다.
        redis.expire(zk, ttl.plusSeconds(60));
        //다 만들었다는 표시임
        redis.opsForValue().set(readyKey(userId), "1", ttl);

    }
    // cursor 보다 작은 아이디를 최신순으로 size개, cursor==null이면 처음부터
    public List<FeedEntry> page(Long userId, Long cursor, int size){
        // null일때 무한대. 무한대는 즉 첫번째 커서라는 의미
        double max = cursor == null ? Double.POSITIVE_INFINITY : cursor - 1;
        // redis zset의 정렬 결과를 받음
        Set<ZSetOperations.TypedTuple<String>> tuples = redis.opsForZSet()
                .reverseRangeByScoreWithScores(zKey(userId), Double.NEGATIVE_INFINITY
                        ,max,0,size);
        List<FeedEntry> feedEntries = new ArrayList<>();
        if(tuples != null){
            tuples.forEach(
                    t ->
                            feedEntries.add(
                                    FeedEntry.from(t.getValue(), t.getScore()
                            )
                            )
            );

        }
        return feedEntries;
    }
    // 접속 종료때 사용할것 같다고 적었는데, 전혀 상관없음.
    // 캐시 무효화 하는 함수임. ready키만 지우면 다음 읽기에 isReady가 false가 되어
    // rebuild가 실행됨. 팔로, 언팔로 직후 호출하는 용도임.
    public void evict(Long userId){
        redis.delete(readyKey(userId));
    }

    /**
     * 내 피드 캐시를 "커밋이 끝난 뒤에" 무효화한다.
     *
     * 왜 커밋 뒤인가 (outbox 기록이 커밋 전인 것과 반대):
     *  - outbox 는 업무 데이터와 같이 저장되거나 같이 취소돼야 해서 커밋 전(BEFORE_COMMIT).
     *  - 캐시 무효화는 커밋된 결과를 보고 해야 하는 부가 작업이라 커밋 후.
     *    커밋 전에 지우면, 커밋되기 직전에 다른 요청이 피드를 열어 아직 커밋 안 된(옛) 목록으로
     *    캐시를 다시 채울 수 있다 → 새 글이 TTL(60초) 동안 안 보인다.
     *    그리고 롤백되면 애초에 지울 필요가 없었다.
     *
     * 왜 필요했나 (2026-11-30 장애 실험): 예전에는 트랜잭션 안에서 evict 를 바로 불러서,
     * Redis 가 죽으면 evict 예외 → 글 저장까지 롤백됐다. 기다리는 동안 DB 행 잠금과 커넥션도 쥐고 있었다.
     *
     * @TransactionalEventListener(phase = AFTER_COMMIT) 도 내부에서 이 방식(TransactionSynchronization)으로 동작한다.
     * 여기서는 이벤트를 따로 만들지 않고 직접 예약했다.
     */
    public void evictAfterCommit(Long userId) {
        // ① 지금 트랜잭션 안에서 실행 중인가? (@Transactional 메서드 안이면 true)
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // ② 지금 실행하지 않고, 현재 트랜잭션에 "끝나면 이것도 해 줘" 라고 예약만 걸어 둔다.
            //    커밋이 끝난 뒤라 행 잠금은 풀려 있다. 커넥션은 afterCommit 까지 끝나야 반납된다
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                // ③ 커밋이 "성공한 직후"에만 불린다. 롤백되면 불리지 않는다 (지울 필요가 없으니 맞는 동작)
                @Override
                public void afterCommit() {
                    try {
                        // ④ 실제 무효화. Redis 가 죽어 있으면 spring.data.redis.timeout 만큼 기다린 뒤 예외
                        evict(userId);
                    } catch (Exception e) {
                        // ⑤ 실패해도 로그만 남긴다. 커밋은 이미 끝나서 되돌릴 것이 없고,
                        //    다시 던지면 글은 저장됐는데 사용자에게는 에러가 보이는 "거짓 실패"가 된다.
                        //    캐시는 TTL(60초)이 지나면 어차피 다시 만들어지므로 잠깐 옛 목록이 보이는 정도로 끝난다
                        log.error("Failed to evict feed cache after commit for userId: {}", userId, e);
                    }
                }
            });
        } else {
            // ⑥ 트랜잭션 밖에서 불렸다면 예약할 곳이 없으니 바로 실행하되, 같은 이유로 예외는 로그만
            try {
                evict(userId);
            } catch (Exception e) {
                log.error("Failed to evict feed cache for userId: {}", userId, e);
            }
        }
    }
}

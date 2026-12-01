package com.example.login.feed;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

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
    public List<FeedEntry> page (Long userId, Long cursor, int size){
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
}

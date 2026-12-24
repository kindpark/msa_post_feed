package com.example.postfeed.feed.service;

import com.example.postfeed.feed.cache.FeedCache;
import com.example.postfeed.feed.cache.FeedEntry;
import com.example.postfeed.feed.dto.FeedPageResponseDto;
import com.example.postfeed.feed.client.FollowReader;
import com.example.postfeed.post.entity.Post;
import com.example.postfeed.post.repository.PostRepository;
import com.example.postfeed.post.dto.PostResponseDto;
import com.example.postfeed.post.repository.PostTimeView;
import com.example.postfeed.postlike.repository.PostLikeRepository;
import com.example.postfeed.repost.entity.Repost;
import com.example.postfeed.repost.repository.RepostRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.domain.Limit;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
@Slf4j
@Service
public class FeedService {
    //private final UserClient userClient;
    private final PostRepository postRepository;
    private final FeedCache feedCache;
    private final PostLikeRepository postLikeRepository;
    private final RepostRepository repostRepository;
    private final int cacheSize;
    private final FollowReader followReader;
    private final TransactionTemplate readTransaction;
    // 피드 캐시 사이즈 때문에 requireArgsconstructor 쓰지않음
    public FeedService(
            //UserClient userClient,
            PostRepository postRepository,
            FeedCache feedCache,
            PostLikeRepository postLikeRepository,
            RepostRepository repostRepository,
            @Value("${feed.cache-size:200}") int cacheSize,
            FollowReader followReader,
            PlatformTransactionManager transactionManager
    ){
        //this.userClient = userClient;
        this.postRepository = postRepository;
        this.feedCache = feedCache;
        this.postLikeRepository = postLikeRepository;
        this.repostRepository = repostRepository;
        this.cacheSize = cacheSize;
        this.followReader = followReader;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
    }

    // 그동안 DB 커넥션을 쥐고 있으면 user-service 가 느려질 때 커넥션 풀까지 바닥난다.
    // DB 조회는 각 repository 트랜잭션과 아래 toPage 의 트랜잭션에서만 한다
    public FeedPageResponseDto getFeed(
            Long userId,
            Long cursor,
            int size) {
        int pageSize = Math.min(Math.max(size, 1), 50);
        // redis 다운
        boolean redisDown = false;
        boolean isReady = false;
        List<FeedEntry> fetchedIds = null;
        List<FeedEntry> dbEntries = null;
        try{
            isReady = feedCache.isReady(userId);
        }catch(RedisConnectionFailureException | QueryTimeoutException e){
            log.warn("Redis isReady 실패 {} {}", userId, e.toString());
            redisDown = true;
        }
        if(!isReady && !redisDown){
            dbEntries = setFeedCache(userId);
            try{
                feedCache.rebuild(userId, dbEntries);
            }catch(RedisConnectionFailureException | QueryTimeoutException e){
                log.warn("Redis rebuild 실패 (userId: {}) {}", userId, e.toString());
                redisDown = true;
            }
        }
        if(!redisDown){
            try {
                // 이번 페이지의 ID를 꺼낸다.
                fetchedIds = feedCache.page(userId, cursor, pageSize + 1);
            }catch(RedisConnectionFailureException | QueryTimeoutException e) {
                log.warn("Redis 장애로 인해 DB Fallback으로 피드를 조회합니다. userId: {} {}", userId, e.toString());
                redisDown = true;
            }

        }
        if(redisDown){
            // 담을 파일의 null 확인
            if(dbEntries == null){
                dbEntries = setFeedCache(userId);
            }
            //dbentries의 null 확인을 했기에, dbentries의 filter
            if(cursor != null) {
                dbEntries = dbEntries.stream()
                        .filter(entry -> entry.score() < cursor)
                        .toList();
            }
            int limit = Math.min(dbEntries.size(), pageSize+1);
            fetchedIds = dbEntries.subList(0, limit);
        }

        List<FeedEntry> entries = fetchedIds;
        // 글의 이미지 목록이 지연 로딩이라 조회와 DTO 변환을 한 트랜잭션에 묶는다
        return readTransaction.execute(status -> toPage(userId, entries, pageSize));
    }

    private FeedPageResponseDto toPage(Long userId, List<FeedEntry> fetchedIds, int pageSize) {
        // hasNext 판별 및 초과분 제거
        boolean hasNext = fetchedIds.size() > pageSize;
        List<FeedEntry> targetEntries = hasNext ? fetchedIds.subList(0, pageSize) : fetchedIds;
        // 타겟 아이디에 게시글이 없다면 빈걸 리턴
        List<Long> targetIds = targetEntries.stream().map(FeedEntry::postId).toList();
        if(targetIds.isEmpty()){
            return new FeedPageResponseDto(List.of(),null);
        }

        // 글을 가져온 뒤 꺼낸 순서대로 재정렬
        Map<Long, Post> postMap = postRepository.findAllById(targetIds).stream()
                .collect(Collectors.toMap(Post::getId, Function.identity()));

        // 좋아요 여부 일괄 조회 (N+1 방지)
        Set<Long> likedPostIds = postLikeRepository.findLikedPostIds(targetIds, userId);

        // 리포스트 여부 일괄 조회
        Set<Long> repostedPostIds = repostRepository.findRepostedPostIds(targetIds, userId);
        // dto 변환
        List<PostResponseDto> items = new ArrayList<>();
        for(FeedEntry entry : targetEntries){
            Post p = postMap.get(entry.postId());
            if(p == null){
                continue;
            }
            items.add(PostResponseDto.from(p, likedPostIds.contains(entry.postId()), repostedPostIds.contains(entry.postId()), entry.repostUserId()));
        }
        // nextCursor 계산 및 반환
        Long nextCursor = hasNext ? targetEntries.getLast().score() : null;


        return new FeedPageResponseDto(items, nextCursor);
    }
    private List<FeedEntry> setFeedCache(Long userId){
        List<Long> authorIds = new ArrayList<>(followReader.followingIds(userId));
        authorIds.add(userId);

        List<PostTimeView> posts = postRepository.findByFollowingIdAndCreatedAt(authorIds, Limit.of(cacheSize));
        List<Repost> reposts = repostRepository.findRecentByUserIds(authorIds, Limit.of(cacheSize));

        List<FeedEntry> entries = new ArrayList<>();
        for(PostTimeView p : posts){
            entries.add(FeedEntry.post(p.getId(), p.getCreatedAt()));
        }
        for(Repost p : reposts){
            entries.add(FeedEntry.repost(p.getPostId(), p.getUserId(), p.getCreatedAt()));
        }
        entries.sort(Comparator.comparingLong(FeedEntry::score).reversed());
        if (entries.size() > cacheSize) {
            entries.subList(cacheSize, entries.size()).clear();
        }
        return entries;
    }
}

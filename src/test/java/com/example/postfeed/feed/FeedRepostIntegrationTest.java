package com.example.postfeed.feed;

import com.example.postfeed.feed.dto.FeedPageResponseDto;
import com.example.postfeed.feed.service.FeedService;
import com.example.postfeed.TestcontainersConfiguration;
import com.example.postfeed.feed.client.FollowReader;
import com.example.postfeed.post.dto.PostResponseDto;
import com.example.postfeed.post.entity.Post;
import com.example.postfeed.post.repository.PostRepository;
import com.example.postfeed.repost.repository.RepostRepository;
import com.example.postfeed.repost.service.RepostService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 재게시가 피드에 들어가는지 확인한다 (결정 2026-11-30: 원글 항목과 재게시 항목을 둘 다 유지).
 *
 *   재게시 = 글을 복사하지 않고, 같은 글을 가리키는 피드 항목을 "재게시한 시각"에 하나 더 두는 것.
 *   그래서 오래된 글도 재게시하면 팔로워 피드 위쪽에 오고, 원글 항목은 원래 자리에 남는다.
 *
 * 지금 코드에서는 실패해야 정상이다: 피드는 팔로우한 사람의 원글만 글 id 순으로 담는다.
 *
 * 재게시한 사람은 응답의 "repostedBy" 필드로 확인한다. 아직 PostResponseDto 에 없는 필드라
 * getter 대신 JSON 으로 읽는다 (지금도 컴파일되고, 실행하면 실패하게). 필드를 만든 뒤 getter 로 바꿔도 된다.
 */
@SpringBootTest(properties = {
        // application.properties 의 spring.data.redis.timeout=1 은 단위가 없어 1ms 로 읽힌다 (과제 5).
        // 그대로면 Redis 명령이 가끔 시간 초과로 실패해서, 이 테스트가 보려는 것과 다른 이유로 깨진다
        "spring.data.redis.timeout=2s"
})
@Import(TestcontainersConfiguration.class)
class FeedRepostIntegrationTest {

    // 다른 테스트의 글과 섞이지 않게 잘 안 쓰는 id 를 쓴다
    static final Long A = 101L; // 글쓴이
    static final Long B = 102L; // 재게시한 사람
    static final Long C = 103L; // 피드 주인

    @Autowired
    FeedService feedService;
    @Autowired
    RepostService repostService;
    @Autowired
    PostRepository postRepository;
    @Autowired
    RepostRepository repostRepository;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    ObjectMapper objectMapper;

    // 진짜 구현(HttpFollowReader)은 user-service 를 HTTP 로 부른다. 테스트에서는 팔로우 관계를 직접 정한다
    @MockitoBean
    FollowReader followReader;

    @BeforeEach
    void clean() {
        // 앞 테스트의 글·재게시가 남으면 피드에 섞이므로 지운다.
        // 글은 @SQLDelete 라 soft delete 되고, @SQLRestriction 때문에 조회에서 빠진다
        repostRepository.deleteAll();
        postRepository.deleteAll();
        // 피드 캐시가 남아 있으면 60초 동안 다시 만들지 않으므로 비운다 (테스트 전용 컨테이너라 안전)
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    private Post write(Long userId, String content) {
        return postRepository.save(Post.builder().userId(userId).content(content).build());
    }

    /** 피드 한 페이지를 (글 id, 재게시한 사람) 쌍으로 바꾼다. 원글 항목이면 재게시한 사람은 null */
    private List<Item> items(FeedPageResponseDto page) {
        List<Item> result = new ArrayList<>();
        for (PostResponseDto p : page.getPosts()) {
            JsonNode by = objectMapper.valueToTree(p).path("repostedBy");
            result.add(new Item(p.getId(), by.isMissingNode() || by.isNull() ? null : by.asLong()));
        }
        return result;
    }

    record Item(Long postId, Long repostedBy) {
        static Item original(Post post) { return new Item(post.getId(), null); }
        static Item repost(Post post, Long by) { return new Item(post.getId(), by); }
    }

    @Test
    void 오래된_글을_재게시하면_팔로워_피드_첫_칸에_온다() {
        // given: A 가 P1 을 먼저 쓰고 그 뒤에 P2, P3 을 쓴다. C 는 B 만 팔로우한다
        Post p1 = write(A, "오래된 글");
        write(A, "새 글 1");
        write(A, "새 글 2");
        when(followReader.followingIds(C)).thenReturn(List.of(B));

        // when: B 가 오래된 P1 을 재게시한다
        repostService.repost(B, p1.getId());

        // then: C 의 피드 첫 칸이 "B 가 재게시한 P1"
        List<Item> feed = items(feedService.getFeed(C, null, 10));
        assertThat(feed).first().isEqualTo(Item.repost(p1, B));
    }

    @Test
    void 원글과_재게시_항목이_둘_다_남는다() {
        // given: C 는 A 와 B 를 둘 다 팔로우한다
        Post p1 = write(A, "오래된 글");
        Post p2 = write(A, "새 글 1");
        Post p3 = write(A, "새 글 2");
        when(followReader.followingIds(C)).thenReturn(List.of(A, B));

        // when
        repostService.repost(B, p1.getId());

        // then: 재게시 항목은 맨 위, 원글 P1 은 원래 자리(맨 아래)에 그대로
        List<Item> feed = items(feedService.getFeed(C, null, 10));
        assertThat(feed).containsExactly(
                Item.repost(p1, B),
                Item.original(p3),
                Item.original(p2),
                Item.original(p1));
    }

    @Test
    void 커서로_이어_읽어도_빠지거나_겹치는_항목이_없다() {
        // given: 위와 같은 피드를 2개씩 나눠 읽는다. 커서가 글 id 가 아니라 "언제"여야 통과한다
        Post p1 = write(A, "오래된 글");
        Post p2 = write(A, "새 글 1");
        Post p3 = write(A, "새 글 2");
        when(followReader.followingIds(C)).thenReturn(List.of(A, B));
        repostService.repost(B, p1.getId());

        // when
        FeedPageResponseDto first = feedService.getFeed(C, null, 2);
        FeedPageResponseDto second = feedService.getFeed(C, first.getNextCursor(), 2);

        // then
        List<Item> all = new ArrayList<>(items(first));
        all.addAll(items(second));
        assertThat(all).containsExactlyElementsOf(Arrays.asList(
                Item.repost(p1, B),
                Item.original(p3),
                Item.original(p2),
                Item.original(p1)));
    }

    @Test
    void 재게시를_취소하면_재게시_항목만_사라진다() {
        // given
        Post p1 = write(A, "오래된 글");
        Post p2 = write(A, "새 글 1");
        when(followReader.followingIds(C)).thenReturn(List.of(A, B));
        repostService.repost(B, p1.getId());

        // when: 같은 버튼을 한 번 더 누르면 취소 (토글)
        repostService.repost(B, p1.getId());
        // C 의 피드 캐시는 B 의 행동으로 비워지지 않는다 (최대 60초 늦게 반영). 여기서는 바로 다시 만들게 비운다
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();

        // then: 원글 항목은 그대로
        List<Item> feed = items(feedService.getFeed(C, null, 10));
        assertThat(feed).containsExactly(Item.original(p2), Item.original(p1));
    }

    @Test
    void 팔로우_조회는_DB_트랜잭션_밖에서_한다() {
        // user-service 응답을 기다리는 동안 DB 커넥션을 쥐고 있으면 안 된다
        Post p1 = write(A, "글");
        when(followReader.followingIds(C)).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return List.of(A);
        });

        assertThat(items(feedService.getFeed(C, null, 10))).containsExactly(Item.original(p1));
    }
}

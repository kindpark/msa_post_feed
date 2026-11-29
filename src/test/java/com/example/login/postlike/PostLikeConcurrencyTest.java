package com.example.login.postlike;

import com.example.login.TestcontainersConfiguration;
import com.example.login.common.BusinessException;
import com.example.login.common.ErrorCode;
import com.example.login.post.entity.Post;
import com.example.login.post.repository.PostRepository;
import com.example.login.post.service.PostService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Import(TestcontainersConfiguration.class)
public class PostLikeConcurrencyTest {
    @Autowired
    PostService postService;
    @Autowired
    PostRepository postRepository;
    @Autowired
    PostLikeService postLikeService;
    @Autowired
    PostLikeRepository postLikeRepository;
    @AfterEach
    void tearDown() {
        postLikeRepository.deleteAllInBatch();
        postRepository.deleteAllInBatch();
    }
    @Test
    void postlike100() throws InterruptedException{
        // give
        Post savedPost = postRepository.save(Post.builder()
                .content("1")
                .userId(1L)
                .commentCount(0)
                .repostCount(0)
                .commentCount(0)
                .quoteCount(0)
                .isDeleted(false)
                .build());
        Long postId = savedPost.getId();

        int count = 100;
        ExecutorService executorService = Executors.newFixedThreadPool(100);
        CountDownLatch readyLatch = new CountDownLatch(count); // 모든 스레드를 준비
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(count);
        AtomicInteger failCount = new AtomicInteger(0);
        // when
        for(int i = 1; i <= count; i++){
            final long userId = i;
            executorService.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await(); // 모든 스레드가 모일 때까지 대기 후 동시 실행
                    postLikeService.toggle(postId, userId);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch(Exception e){
                    failCount.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }
        readyLatch.await(30, TimeUnit.SECONDS);
        startLatch.countDown();
        doneLatch.await(30, TimeUnit.SECONDS);
        executorService.shutdown();
        // then: DB에서 최신 Post를 다시 조회해서 검증
        Post resultPost = postRepository.findById(postId).orElseThrow();
        assertEquals(0, failCount.get());
        assertEquals(100, postLikeRepository.count());
        assertEquals(100, resultPost.getLikeCount());
    }
}

package com.example.login.post.service;

import com.example.login.common.BusinessException;
import com.example.login.common.ErrorCode;
import com.example.login.event.EventMessage;
import com.example.login.feed.FeedCache;
import com.example.login.post.dto.PostWithLiked;
import com.example.login.post.dto.PostCountDto;
import com.example.login.post.dto.PostPageResponseDto;
import com.example.login.post.dto.PostRequestDto;
import com.example.login.post.dto.PostResponseDto;
import com.example.login.post.entity.Post;
import com.example.login.post.repository.PostRepository;
import com.example.login.repost.RepostService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

@Service
@Slf4j
@RequiredArgsConstructor
public class PostService {
    private final PostRepository postRepository;
    private final RepostService repostService;
    private final FeedCache feedCache;
    private final ApplicationEventPublisher eventPublisher;

    // 내꺼 조회
    @Transactional(readOnly = true)
    public List<PostResponseDto> getMyPosts(Long userId){
        //내 글목록을 조회 (글쓴이도 나, 보는 사람도 나)
        List<PostWithLiked> rows = postRepository.findByUserIdWithLiked(userId, userId);
        return rows.stream()
                .map(row -> PostResponseDto.from(row.getPost(), row.getLiked(), row.getReposted()))
                .toList();
    }
    // 전체 조회
    @Transactional(readOnly = true)
    public List<PostResponseDto> getAllPosts(Long viewerId){
        return postRepository.findAllWithLiked(viewerId)
                .stream()
                .map(row -> PostResponseDto.from(row.getPost(), row.getLiked(), row.getReposted()))
                .toList();
    }
    // 상세 조회
    @Transactional(readOnly = true)
    public PostResponseDto getPost(Long postId, Long viewerId){
        PostWithLiked row = postRepository.findByIdWithLiked(postId, viewerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.POST_NOT_FOUND));
        return PostResponseDto.from(row.getPost(), row.getLiked(), row.getReposted());
    }
    //좋아요 토글(postlike로 주요 기능 이관)

    //댓글작성(단순 게시판의 답글 개념이 아니라, X마냥 피드의 답글을 남기는 개념)
    //long id가 글의 id
    //JPA의 @ManyToOne 같은 연관관계를 따로 만들 필요가 없습니다.
    // PostLike에서 postId를 숫자로 저장한 것과 같은 방식입니다.
    // 숫자를 넣어 저장하면 그게 관계입니다.
    @Transactional
    public PostResponseDto createReply(
            PostRequestDto dto,
            Long parentId,
            Long userId){
        // 부모글 있는지 확인
        Post parent = postRepository.findById(parentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.POST_NOT_FOUND));
        // 있다면 답글 작성
        Post post = Post.builder()
                .rootId((parent.getRootId() != null) ? parent.getRootId() : parent.getId())
                //parentId의 sonId 관계 설정
                .parentId(parentId)
                .userId(userId)
                .content(dto.getContent())
                .build();
        post.changeImages(dto.getImageUrls());
        //답글 증가
        postRepository.increaseComment(parentId);
        //세이브(답글로)
        postRepository.save(post);

        eventPublisher.publishEvent(
                EventMessage.ofReply(userId,
                        parent.getUserId(),
                        post.getId(),
                        parentId));

        return PostResponseDto.from(post, false, false);
    }
    // 댓글과 글의 관계

    // 쓰레드 목록(마찬가지로 게시판의 댓글을 보는 기능이 아니라, X마냥 피드의 답글을 보는 개념)
    // 루트 id
    @Transactional(readOnly = true)
    public PostPageResponseDto getReplies(
            Long viewerId,
            Long postId,
            Long cursor,
            int size){
        int pageSize = Math.min(Math.max(size, 1), 50);
        List<PostWithLiked> rows = postRepository.findThreadWithLiked(postId,
                 cursor, viewerId, Limit.of(pageSize+1));
        boolean hasNext = rows.size() > pageSize;
        // 넘치면 버리고 이번분만 남김
        List<PostWithLiked> page = hasNext ? rows.subList(0, pageSize) : rows;

        // 얻기로 한 페이지 수 만큼
        Long nextCursor = hasNext ? page.get(page.size() - 1).getPost().getId() : null;

        // 포스트 수 만큼 페이지 가져옴
        List<PostResponseDto> posts = page.stream()
                .map(row -> PostResponseDto.from(row.getPost(), row.getLiked(), row.getReposted()))
                .toList();
        //이것을 반환
        return new PostPageResponseDto(posts, nextCursor);
    }
    //C
    @Transactional
    public PostResponseDto createPost(
            PostRequestDto dto,
            Long userId){
        Post post = Post.builder()
                .userId(userId)
                .content(dto.getContent())
                .build();
        post.changeImages(dto.getImageUrls());
        Post saved = postRepository.save(post);
        evictFeedCacheAfterCommit(userId);
        return PostResponseDto.from(saved, false, false);
    }
    //U
    @Transactional
    public PostResponseDto updatePost(
            Long postId,
            Long userId,
            PostRequestDto dto){
        PostWithLiked row = postRepository.findByIdWithLiked(postId, userId)
                .orElseThrow(()-> new BusinessException(ErrorCode.POST_NOT_FOUND));
        Post post = row.getPost();
        post.update(userId, dto.getContent(), dto.getImageUrls());

        return PostResponseDto.from(post, row.getLiked(), row.getReposted());
    }
    //D
    //soft delete로 방향 수정
    @Transactional
    public void deletePost(Long postId, Long userId){
        // 삭제할 게시글이 존재하는지 확인 및 조회
        Post post = postRepository.findById(postId)
                .orElseThrow(() -> new BusinessException(ErrorCode.POST_NOT_FOUND));

        // 권한 검증: 게시글의 작성자와 현재 로그인한 유저의 ID가 일치하는지 확인
        if (!post.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }

        // 검증을 통과하면 데이터베이스에서 삭제 진행
        // (entity에서 조건을 바꿔놔서 update가 실제로 진행)
        postRepository.delete(post);
        //원글이 아닐때
        if(post.getParentId() != null){
            postRepository.decreaseComment(post.getParentId());
        }
        if(post.getQuoteId() != null){
            postRepository.decreaseQuoteCount(post.getQuoteId());
        }
        // 원글·답글·인용 모두 내 피드 캐시를 비운다
        evictFeedCacheAfterCommit(userId);
    }

    @Transactional(readOnly = true)
    public Boolean existsPost(Long postId){

        return postRepository.existsById(postId);
    }

    // 탭 목록 반환을 위한것
    @Transactional(readOnly = true)
    public PostPageResponseDto getUserPosts(
            Long viewerId,
            Long targetUserId,
            String tab,
            Long cursor,
            int size) {
        if(targetUserId == null){
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        }
        int pageSize = Math.min(Math.max(size, 1), 50);
        if(tab.equals("reposts")){
            return repostService.getUserReposts(viewerId, targetUserId, cursor, size);
        }
        List<PostWithLiked> rows = switch(tab){
            case "posts" -> postRepository.findUserRootPostsWithCursor(viewerId, targetUserId, cursor, Limit.of(pageSize+1));
            case "replies" -> postRepository.findUserRepliesPostsWithCursor(viewerId, targetUserId, cursor, Limit.of(pageSize+1));
            case "media" -> postRepository.findUserMediaPostsWithCursor(viewerId, targetUserId, cursor, Limit.of(pageSize+1));
            default -> postRepository.findUserRootPostsWithCursor(viewerId, targetUserId, cursor, Limit.of(pageSize+1));
        };
        boolean hasNext = rows.size() > pageSize;
        // 넘치면 버리고 이번분만 남김
        List<PostWithLiked> page = hasNext ? rows.subList(0, pageSize) : rows;

        // 얻기로 한 페이지 수 만큼(포스트, 이미지, 답글)
        Long nextCursor = hasNext ? page.get(page.size() - 1).getPost().getId() : null;
        // 포스트 수 만큼 페이지 가져옴
        List<PostResponseDto> posts = page.stream()
                .map(row -> PostResponseDto.from(row.getPost(), row.getLiked(), row.getReposted()))
                .toList();
        // 3. Entity 리스트를 PostPageResponseDto로 변환하여 반환
        return new PostPageResponseDto(posts, nextCursor);
    }
    @Transactional
    public PostCountDto getPostCount(Long userId) {

        Long count =  postRepository.countByUserId(userId);

        return PostCountDto.builder()
                .count(count)
                .build();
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
     * 왜 필요했나 (2026-11-30 장애 실험): 예전에는 트랜잭션 안에서 feedCache.evict 를 바로 불러서,
     * Redis 가 죽으면 evict 예외 → 글 저장까지 롤백됐다. 기다리는 동안 DB 행 잠금과 커넥션도 쥐고 있었다.
     *
     * @TransactionalEventListener(phase = AFTER_COMMIT) 도 내부에서 이 방식(TransactionSynchronization)으로 동작한다.
     * 여기서는 이벤트를 따로 만들지 않고 직접 예약했다.
     */
    private void evictFeedCacheAfterCommit(Long userId) {
        // ① 지금 트랜잭션 안에서 실행 중인가? (@Transactional 메서드 안이면 true)
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // ② 지금 실행하지 않고, 현재 트랜잭션에 "끝나면 이것도 해 줘" 라고 예약만 걸어 둔다.
            //    그래서 Redis 를 기다리는 동안 DB 잠금·커넥션을 쥐고 있지 않는다 (커밋이 이미 끝난 뒤라서)
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                // ③ 커밋이 "성공한 직후"에만 불린다. 롤백되면 불리지 않는다 (지울 필요가 없으니 맞는 동작)
                @Override
                public void afterCommit() {
                    try {
                        // ④ 실제 무효화. Redis 가 죽어 있으면 spring.data.redis.timeout 만큼 기다린 뒤 예외
                        feedCache.evict(userId);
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
                feedCache.evict(userId);
            } catch (Exception e) {
                log.error("Failed to evict feed cache for userId: {}", userId, e);
            }
        }
    }
}

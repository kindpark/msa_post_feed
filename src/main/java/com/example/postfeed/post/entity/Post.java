package com.example.postfeed.post.entity;

import com.example.postfeed.global.common.BusinessException;
import com.example.postfeed.global.common.ErrorCode;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.*;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Getter
@NoArgsConstructor(access= AccessLevel.PROTECTED)
@DynamicUpdate
@SQLDelete(sql = "update posts set is_deleted=true where id = ?")
@SQLRestriction("is_deleted = false")
@EntityListeners(AuditingEntityListener.class)
@Table(name = "posts",
        indexes = @Index(name = "idx_post_user_id", columnList = "user_id"))
public class Post {
    //글 그자체의 ID
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    //글 작성자
    private Long userId;
    // 답글 만들기 위한것(없으면 null)
    private Long parentId;
    // 이 게시글 형 대화가 시작된 원본 글의 id
    private Long rootId;

    private Long quoteId;

    @Column(length=1000)
    private String content;

    private String imageUrl;
    @ElementCollection
    @CollectionTable(name="post_images")
    @OrderColumn(name="sort_order")
    @BatchSize(size=100)
    private List<String> imageUrls=new ArrayList<>();

    @Column(nullable=false)
    private Integer likeCount=0;
    @Column(nullable = false)
    private Integer commentCount=0;
    @Column(nullable = false)
    private Integer repostCount=0;
    @Column(nullable = false)
    private Integer quoteCount=0;
    @CreationTimestamp
    @Column(updatable = false)
    private LocalDateTime createdAt;
    @UpdateTimestamp
    private LocalDateTime updatedAt;

    // 삭제 상태 필드 기본값은 false
    @Column(nullable = false)
    private boolean isDeleted = false;

    // 글을 쓸 때 정하는 값만 받는다. 카운트와 삭제 여부는 0, false 로 시작한다
    @Builder
    private Post(Long userId, Long parentId, Long rootId, Long quoteId, String content) {
        this.userId = userId;
        this.parentId = parentId;
        this.rootId = rootId;
        this.quoteId = quoteId;
        this.content = content;
    }

    public void update(Long userId, String content, List<String> imageUrls){
        if(!userId.equals(this.userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        this.content = content;
        changeImages(imageUrls);
    }

    public void changeImages(List<String> urls){
        List<String> newImageUrls = (urls == null) ? List.of() : urls;

        this.imageUrls.clear();
        this.imageUrls.addAll(newImageUrls);

        this.imageUrl = newImageUrls.isEmpty() ? null : newImageUrls.getFirst();
    }
}

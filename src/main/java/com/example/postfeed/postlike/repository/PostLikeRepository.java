package com.example.postfeed.postlike.repository;

import com.example.postfeed.postlike.entity.PostLike;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface PostLikeRepository extends JpaRepository<PostLike, Long> {
    Optional<PostLike> findByPostIdAndUserId(Long postId, Long userId);

    @Query("SELECT l.postId FROM PostLike l WHERE l.postId IN :postIds AND l.userId = :userId")
    Set<Long> findLikedPostIds(@Param("postIds") Collection<Long> postIds, @Param("userId") Long userId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from PostLike l" +
            " where l.userId =:userId")
    void deleteAllByUserId(@Param("userId") Long userId);
    @Query("select l" +
            " from PostLike l" +
            " where l.postId =:postId" +
                " and( :cursor is null or l.id < :cursor)" +
            " order by l.id desc")
    List<PostLike> findPostLikesByPostId(@Param("postId") Long postId, @Param("cursor") Long cursor, Limit limit);
}

package com.example.postfeed.post.dto;


import com.example.postfeed.post.entity.Post;

public interface PostWithLiked {
    Post getPost();
    Boolean getLiked();
    Boolean getReposted();
}

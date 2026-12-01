package com.example.login.feed;

public record FeedEntry(
        Long postId,
        String repostBy,
        Double score
) {
}

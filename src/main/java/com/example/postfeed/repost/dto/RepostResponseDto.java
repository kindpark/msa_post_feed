package com.example.postfeed.repost.dto;

public record RepostResponseDto(
        boolean reposted,
        Integer repostCount
) {
}

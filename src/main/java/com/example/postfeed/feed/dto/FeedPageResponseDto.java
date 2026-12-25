package com.example.postfeed.feed.dto;

import com.example.postfeed.post.dto.PostResponseDto;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

public record FeedPageResponseDto (
    List<PostResponseDto> posts,
    Long nextCursor
){}

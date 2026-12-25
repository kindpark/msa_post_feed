package com.example.postfeed.post.dto;

import java.util.List;

public record PostPageResponseDto (
    List<PostResponseDto> posts,
    Long nextCursor
){ }

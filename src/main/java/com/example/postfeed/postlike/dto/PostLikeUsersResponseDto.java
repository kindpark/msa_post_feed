package com.example.postfeed.postlike.dto;

import java.util.List;

public record PostLikeUsersResponseDto(
    List<Long> userIds,
    Long nextCursor
) {
}

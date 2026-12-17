package com.example.login.postlike;

import java.util.List;

public record PostLikeUsersResponseDto(
    List<Long> userIds,
    Long nextCursor
) {
}

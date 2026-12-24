package com.example.postfeed.post.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class PostPageResponseDto {
    // PostResponseDto에 nextCursor를 넣으면 안 되는 이유는,
    // 글 하나를 응답할 때도 의미 없는 nextCursor:
    // null이 붙어 나가기 때문이다. 상호 다른 역할을 하는 Dto라 나누는게 맞다.
    private List<PostResponseDto> posts;
    private Long nextCursor;

}

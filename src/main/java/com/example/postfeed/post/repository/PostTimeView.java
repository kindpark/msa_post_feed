package com.example.postfeed.post.repository;

import java.time.LocalDateTime;

public interface PostTimeView {
    Long getId();
    LocalDateTime getCreatedAt();
}

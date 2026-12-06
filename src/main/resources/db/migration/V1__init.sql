create table outbox(
    id BIGINT NOT NULL AUTO_INCREMENT,
        event_id VARCHAR(36) NOT NULL,
        type VARCHAR(100) NOT NULL,
        payload JSON NOT NULL,
        status VARCHAR(20) NOT NULL,
        attempts INT NOT NULL,
        created_at DATETIME(6) NOT NULL,
        sent_at DATETIME(6),
        primary key (id),
        constraint uk_outbox_event_id unique (event_id),
        index idx_status_id (status, id)
)ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE posts (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT,
    parent_id BIGINT,
    root_id BIGINT,
    quote_id BIGINT,
    content VARCHAR(1000),
    image_url VARCHAR(255),
    like_count INT NOT NULL DEFAULT 0,
    comment_count INT NOT NULL DEFAULT 0,
    repost_count INT NOT NULL DEFAULT 0,
    quote_count INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) not null,
    updated_at DATETIME(6) not null,
    is_deleted BIT(1) NOT NULL,
    PRIMARY KEY (id),
    index idx_post_user_id(user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE post_images (
    post_id BIGINT NOT NULL,
    image_urls VARCHAR(255),
    sort_order INT NOT NULL,
    primary key (post_id, sort_order),
    constraint fk_post_images_post_id foreign key (post_id) references posts (id)
)  ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE post_likes (
    id BIGINT NOT NULL AUTO_INCREMENT,
    post_id BIGINT,
    user_id BIGINT,
    liked_at DATETIME(6) not null,
    PRIMARY KEY (id),
    CONSTRAINT uk_post_user UNIQUE (post_id, user_id),
    INDEX idx_post_like_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE reposts (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    post_id BIGINT NOT NULL,
    created_at DATETIME(6) not null,
    PRIMARY KEY (id),
    CONSTRAINT uk_repost_user_post UNIQUE (post_id, user_id),
    INDEX idx_repost_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
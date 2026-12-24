package com.example.postfeed.feed.cache;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

public record FeedEntry(
        Long postId,
        Long repostUserId,
        long score
) {
    // post repost 구분자
    private static final String PREFIX_POST = "P";
    private static final String PREFIX_REPOST = "R";
    private static final String DELIMITER = ":";

    public static FeedEntry post(Long postId, LocalDateTime createdAt) {
        return new FeedEntry(postId, null, toMicro(createdAt));
    }

    public static FeedEntry repost(Long postId, Long repostedBy, LocalDateTime createdAt) {
        return new FeedEntry(postId, repostedBy, toMicro(createdAt));
    }
    // 문자열로 역할 변경
    public String toMember(){
        if(repostUserId == null){
            return PREFIX_POST + DELIMITER + postId;
        }
        return PREFIX_REPOST + DELIMITER + postId + DELIMITER + repostUserId;
    }

    // redis zset에서 읽은 member, score로 원글 복원
    public static FeedEntry from(String member, double score){
        if (member == null || member.isBlank()) {
            throw new IllegalArgumentException("Feed member must not be null or blank");
        }

        String[] parts = member.split(DELIMITER);
        if (parts.length == 2 && PREFIX_POST.equals(parts[0])) {
            return new FeedEntry(Long.parseLong(parts[1]), null, (long) score);
        }
        if (parts.length == 3 && PREFIX_REPOST.equals(parts[0])) {
            return new FeedEntry(Long.parseLong(parts[1]), Long.parseLong(parts[2]), (long) score);
        }

        throw new IllegalArgumentException("Invalid feed member format: " + member);
    }

    // 1. Instant -> long (실제 계산은 여기서만 수행)
    public static long toMicro(Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }

    // 2. LocalDateTime -> Instant로 변환한 뒤 위 메서드 호출
    public static long toMicro(LocalDateTime dateTime) {
        return toMicro(dateTime.toInstant(ZoneOffset.UTC));
    }
}

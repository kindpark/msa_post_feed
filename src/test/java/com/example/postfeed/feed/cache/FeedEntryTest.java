package com.example.postfeed.feed.cache;

import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import static org.assertj.core.api.Assertions.*;

class FeedEntryTest {

    @Test
    void 원글과_재게시_member_왕복_변환에_성공한다() {
        long score = 1_700_000_000_123_456L;
        FeedEntry original = new FeedEntry(10L, null, score);
        FeedEntry repost = new FeedEntry(10L, 102L, score);

        assertThat(FeedEntry.from(original.toMember(), score)).isEqualTo(original);
        assertThat(FeedEntry.from(repost.toMember(), score)).isEqualTo(repost);
    }

    @Test
    void 과거_시각을_넣으면_현재보다_작은_score가_나온다() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime threeDaysAgo = now.minusDays(3);

        long nowScore = FeedEntry.toMicro(now);
        long pastScore = FeedEntry.toMicro(threeDaysAgo);

        assertThat(pastScore).isLessThan(nowScore);
    }

    @Test
    void 옛_형식_member를_읽으면_예외가_발생한다() {
        assertThatThrownBy(() -> FeedEntry.from("10", 1000.0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

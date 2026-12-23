package com.iooi.emotion.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.DominantEmotionResponse;
import com.iooi.emotion.service.EmotionTrendAggregator.EventPoint;
import com.iooi.emotion.service.EmotionTrendAggregator.FilterType;
import com.iooi.emotion.service.EmotionTrendAggregator.QueryWindow;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * {@link EmotionLabelNormalizer} 与 {@link EmotionTrendAggregator} 单元测试：
 * 覆盖 7 类标签归一化、东八区跨日归属、年/月/周/日 4 种分桶边界与众数平票裁决。
 */
class EmotionTrendAggregatorTest {

    @Test
    void normalizesCanonicalLabelsAndAliases() {
        assertThat(EmotionLabelNormalizer.normalize("  HAPPY ")).isEqualTo("happy");
        assertThat(EmotionLabelNormalizer.normalize("Calm")).isEqualTo("neutral");
        assertThat(EmotionLabelNormalizer.normalize("disgusted")).isEqualTo("disgust");

        assertThatThrownBy(() -> EmotionLabelNormalizer.normalize("excited"))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void resolvesWeekWindowClippedWithinMonth() {
        // 2026-12-01 是周二，因此 Week 4 精准对应 2026-12-21 ~ 2026-12-27（与 docs/API.md 示例一致）
        QueryWindow week4 = EmotionTrendAggregator.resolveWindow("week", 2026, 12, 4, null);
        assertThat(week4.startInclusive()).isEqualTo(OffsetDateTime.parse("2026-12-21T00:00:00+08:00"));
        assertThat(week4.endExclusive()).isEqualTo(OffsetDateTime.parse("2026-12-28T00:00:00+08:00"));

        // Week 5 裁剪在 12 月内：2026-12-28 ~ 2026-12-31（右开边界为 2027-01-01）
        QueryWindow week5 = EmotionTrendAggregator.resolveWindow("week", 2026, 12, 5, null);
        assertThat(week5.startInclusive()).isEqualTo(OffsetDateTime.parse("2026-12-28T00:00:00+08:00"));
        assertThat(week5.endExclusive()).isEqualTo(OffsetDateTime.parse("2027-01-01T00:00:00+08:00"));

        // 2026-12 仅有 5 周，查 Week 6 应返回 400
        assertThatThrownBy(() -> EmotionTrendAggregator.resolveWindow("week", 2026, 12, 6, null))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aggregatesYearMonthWeekDayWithShanghaiTimezoneAndDeterministicTieBreak() {
        // 1. 按日分桶：UTC 17:00 对应东八区次日 01:00，且同桶内平票时后发生者胜出
        List<EventPoint> dayEvents = List.of(
                new EventPoint(1L, OffsetDateTime.parse("2026-12-23T17:10:00Z"), "sad"),   // 东八区 12-24 01:10
                new EventPoint(2L, OffsetDateTime.parse("2026-12-24T01:40:00+08:00"), "happy"), // 平票但时间更晚 -> happy 胜
                new EventPoint(3L, OffsetDateTime.parse("2026-12-24T09:15:00+08:00"), "neutral"),
                new EventPoint(4L, OffsetDateTime.parse("2026-12-24T09:30:00+08:00"), "neutral"),
                new EventPoint(5L, OffsetDateTime.parse("2026-12-24T09:45:00+08:00"), "angry")
        );
        DominantEmotionResponse dayResp = EmotionTrendAggregator.aggregate(FilterType.DAY, dayEvents);
        assertThat(dayResp.data()).containsKeys("01:00", "09:00");
        assertThat(dayResp.data().get("01:00").emotionLabel()).isEqualTo("happy");
        assertThat(dayResp.data().get("09:00").emotionLabel()).isEqualTo("neutral");

        // 2. 按月分桶（Week 1 / Week 4）
        List<EventPoint> monthEvents = List.of(
                new EventPoint(10L, OffsetDateTime.parse("2026-12-01T10:00:00+08:00"), "fear"),
                new EventPoint(11L, OffsetDateTime.parse("2026-12-24T10:00:00+08:00"), "happy")
        );
        DominantEmotionResponse monthResp = EmotionTrendAggregator.aggregate(FilterType.MONTH, monthEvents);
        assertThat(monthResp.data().get("Week 1").emotionLabel()).isEqualTo("fear");
        assertThat(monthResp.data().get("Week 4").emotionLabel()).isEqualTo("happy");

        // 3. 按年分桶（yyyy-MM）
        DominantEmotionResponse yearResp = EmotionTrendAggregator.aggregate(FilterType.YEAR, monthEvents);
        assertThat(yearResp.data().get("2026-12").emotionLabel()).isEqualTo("happy");

        // 4. 按周分桶（yyyy-MM-dd）
        DominantEmotionResponse weekResp = EmotionTrendAggregator.aggregate(FilterType.WEEK, monthEvents);
        assertThat(weekResp.data().get("2026-12-24").emotionLabel()).isEqualTo("happy");
    }

    @Test
    void rejectsInvalidFilterAndCalendarDate() {
        assertThatThrownBy(() -> EmotionTrendAggregator.resolveWindow("quarter", 2026, 1, null, null))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        // 2026 年不是闰年，2 月没有 29 日
        assertThatThrownBy(() -> EmotionTrendAggregator.resolveWindow("day", 2026, 2, null, 29))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }
}

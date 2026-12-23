package com.iooi.emotion.service;

import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.DominantEmotionResponse;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 情绪众数趋势分桶计算器（纯领域计算组件，统一使用 {@code Asia/Shanghai} 时区）。
 *
 * <p>支持 4 种时间维度（对应 docs/API.md §2.5）：
 * <ul>
 *   <li>{@code year}：按月分桶（{@code 2026-01} ~ {@code 2026-12}）</li>
 *   <li>{@code month}：按月内周分桶（{@code Week 1} ~ {@code Week 6}，以周一为每周起点）</li>
 *   <li>{@code week}：按日分桶（{@code 2026-12-21} ~ {@code 2026-12-27}，边界裁剪在当月内）</li>
 *   <li>{@code day}：按小时分桶（{@code 00:00} ~ {@code 23:00}）</li>
 * </ul>
 *
 * <p>众数平票规则：同一分桶内出现次数最多的情绪胜出；若频次相同，以最近一次发生（{@code occurredAt} 最大，
 * 再按 {@code id} 最大）的情绪胜出，保证结果 100% 确定且贴近该时段末的情绪状态。
 */
public final class EmotionTrendAggregator {

    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter YEAR_MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private EmotionTrendAggregator() {
    }

    /**
     * 聚合查询的标准化时间窗口（左闭右开 {@code [startInclusive, endExclusive)}）。
     */
    public record QueryWindow(
            FilterType filterType,
            OffsetDateTime startInclusive,
            OffsetDateTime endExclusive
    ) {}

    /**
     * 趋势统计所需的最小事件投影。
     */
    public record EventPoint(
            Long id,
            OffsetDateTime occurredAt,
            String emotionLabel
    ) {}

    public enum FilterType {
        YEAR, MONTH, WEEK, DAY;

        public static FilterType parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw ApiException.badRequest("filter 参数不能为空，可选值: year / month / week / day");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "year" -> YEAR;
                case "month" -> MONTH;
                case "week" -> WEEK;
                case "day" -> DAY;
                default -> throw ApiException.badRequest("不支持的 filter 类型: " + raw);
            };
        }
    }

    /**
     * 解析并校验趋势查询参数，计算出东八区左闭右开的时间窗口。
     */
    public static QueryWindow resolveWindow(String filter, Integer year, Integer month, Integer week, Integer day) {
        FilterType type = FilterType.parse(filter);
        if (year == null || year < 1970 || year > 9999) {
            throw ApiException.badRequest("year 参数不合法");
        }

        return switch (type) {
            case YEAR -> {
                ZonedDateTime start = LocalDate.of(year, 1, 1).atStartOfDay(SHANGHAI);
                ZonedDateTime end = LocalDate.of(year + 1, 1, 1).atStartOfDay(SHANGHAI);
                yield new QueryWindow(type, start.toOffsetDateTime(), end.toOffsetDateTime());
            }
            case MONTH -> {
                YearMonth ym = parseYearMonth(year, month);
                ZonedDateTime start = ym.atDay(1).atStartOfDay(SHANGHAI);
                ZonedDateTime end = ym.plusMonths(1).atDay(1).atStartOfDay(SHANGHAI);
                yield new QueryWindow(type, start.toOffsetDateTime(), end.toOffsetDateTime());
            }
            case WEEK -> {
                YearMonth ym = parseYearMonth(year, month);
                int totalWeeks = weeksInMonth(ym);
                if (week == null || week < 1 || week > totalWeeks) {
                    throw ApiException.badRequest("week 参数不合法，当月有效范围为 1~" + totalWeeks);
                }
                int firstOffset = ym.atDay(1).getDayOfWeek().getValue() - 1; // 周一=0 .. 周日=6
                // 将该周起止日裁剪在当月 [1, lengthOfMonth] 内，避免跨月污染
                int startDay = Math.max(1, (week - 1) * 7 - firstOffset + 1);
                int endDay = Math.min(ym.lengthOfMonth(), week * 7 - firstOffset);
                ZonedDateTime start = ym.atDay(startDay).atStartOfDay(SHANGHAI);
                ZonedDateTime end = ym.atDay(endDay).plusDays(1).atStartOfDay(SHANGHAI);
                yield new QueryWindow(type, start.toOffsetDateTime(), end.toOffsetDateTime());
            }
            case DAY -> {
                LocalDate targetDate = parseLocalDate(year, month, day);
                ZonedDateTime start = targetDate.atStartOfDay(SHANGHAI);
                ZonedDateTime end = targetDate.plusDays(1).atStartOfDay(SHANGHAI);
                yield new QueryWindow(type, start.toOffsetDateTime(), end.toOffsetDateTime());
            }
        };
    }

    /**
     * 对时间窗口内的事件按目标维度分桶，并选出每个分桶的众数情绪（按分桶键自然升序输出）。
     */
    public static DominantEmotionResponse aggregate(FilterType filterType, List<EventPoint> events) {
        // 先按 bucketKey 归类各情绪的频次及最近发生记录
        Map<String, Map<String, EmotionCounter>> buckets = new HashMap<>();

        for (EventPoint event : events) {
            ZonedDateTime localTime = event.occurredAt().atZoneSameInstant(SHANGHAI);
            String bucketKey = bucketKeyOf(filterType, localTime);
            Map<String, EmotionCounter> labelCounts = buckets.computeIfAbsent(bucketKey, k -> new HashMap<>());
            labelCounts.compute(event.emotionLabel(), (label, existing) -> {
                if (existing == null) {
                    return new EmotionCounter(label, 1, event.occurredAt(), event.id());
                }
                return existing.incrementWith(event.occurredAt(), event.id());
            });
        }

        // 按分桶键升序输出（yyyy-MM / Week N / yyyy-MM-dd / HH:00 字典序即时间升序）
        Map<String, DominantEmotionResponse.EmotionBucket> result = new LinkedHashMap<>();
        buckets.keySet().stream().sorted().forEach(bucketKey -> {
            EmotionCounter winner = buckets.get(bucketKey).values().stream()
                    .max(EmotionCounter.WINNER_ORDER)
                    .orElseThrow();
            result.put(bucketKey, new DominantEmotionResponse.EmotionBucket(winner.label));
        });

        return new DominantEmotionResponse(result);
    }

    /**
     * 计算某条事件在东八区下归属的分桶键。
     */
    static String bucketKeyOf(FilterType filterType, ZonedDateTime shanghaiTime) {
        return switch (filterType) {
            case YEAR -> shanghaiTime.format(YEAR_MONTH_FMT);
            case MONTH -> {
                LocalDate date = shanghaiTime.toLocalDate();
                int firstOffset = date.withDayOfMonth(1).getDayOfWeek().getValue() - 1;
                int weekIndex = (date.getDayOfMonth() - 1 + firstOffset) / 7 + 1;
                yield "Week " + weekIndex;
            }
            case WEEK -> shanghaiTime.toLocalDate().format(DATE_FMT);
            case DAY -> String.format("%02d:00", shanghaiTime.getHour());
        };
    }

    private static YearMonth parseYearMonth(int year, Integer month) {
        if (month == null || month < 1 || month > 12) {
            throw ApiException.badRequest("month 参数不合法，有效范围为 1~12");
        }
        return YearMonth.of(year, month);
    }

    private static LocalDate parseLocalDate(int year, Integer month, Integer day) {
        YearMonth ym = parseYearMonth(year, month);
        if (day == null) {
            throw ApiException.badRequest("day 参数不能为空");
        }
        try {
            return ym.atDay(day);
        } catch (DateTimeException ex) {
            throw ApiException.badRequest("日期不合法: " + year + "-" + month + "-" + day);
        }
    }

    private static int weeksInMonth(YearMonth ym) {
        int firstOffset = ym.atDay(1).getDayOfWeek().getValue() - 1;
        return (ym.lengthOfMonth() - 1 + firstOffset) / 7 + 1;
    }

    /**
     * 单个分桶内某一情绪标签的统计计数器（记录出现次数 + 最近一次发生时间戳与 ID，用于确定性平票裁决）。
     */
    private record EmotionCounter(
            String label,
            int count,
            OffsetDateTime latestOccurredAt,
            Long latestId
    ) {
        static final Comparator<EmotionCounter> WINNER_ORDER = Comparator
                .comparingInt(EmotionCounter::count)
                .thenComparing(c -> c.latestOccurredAt().toInstant())
                .thenComparing(c -> c.latestId() == null ? 0L : c.latestId());

        EmotionCounter incrementWith(OffsetDateTime occurredAt, Long id) {
            boolean isNewer = occurredAt.toInstant().isAfter(this.latestOccurredAt.toInstant())
                    || (occurredAt.toInstant().equals(this.latestOccurredAt.toInstant())
                    && (id != null && (this.latestId == null || id > this.latestId)));
            return new EmotionCounter(
                    this.label,
                    this.count + 1,
                    isNewer ? occurredAt : this.latestOccurredAt,
                    isNewer ? id : this.latestId
            );
        }
    }
}

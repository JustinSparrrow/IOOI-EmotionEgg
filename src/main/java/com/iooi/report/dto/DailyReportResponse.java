package com.iooi.report.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.report.entity.DailyReportEntity;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/**
 * 每日情绪日报响应体（对应 {@code GET /api/reports/{date}}）。
 */
public record DailyReportResponse(
        @JsonProperty("report_date")
        LocalDate reportDate,

        String status,
        long version,

        @JsonProperty("completed_version")
        long completedVersion,

        EmotionCountMap counts,
        String summary,

        @JsonProperty("retry_count")
        int retryCount,

        @JsonProperty("updated_at")
        OffsetDateTime updatedAt
) {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /**
     * 7 类标准情绪的当日计数明细。
     */
    public record EmotionCountMap(
            int happy,
            int sad,
            int angry,
            int neutral,
            int fear,
            int disgust,
            int surprise
    ) {}

    public static DailyReportResponse from(DailyReportEntity entity) {
        OffsetDateTime shanghaiUpdated = entity.getUpdatedAt() == null
                ? null
                : entity.getUpdatedAt().atZoneSameInstant(SHANGHAI).toOffsetDateTime();
        return new DailyReportResponse(
                entity.getReportDate(),
                entity.getStatus(),
                entity.getVersion(),
                entity.getCompletedVersion(),
                new EmotionCountMap(
                        entity.getHappyCount(),
                        entity.getSadCount(),
                        entity.getAngryCount(),
                        entity.getNeutralCount(),
                        entity.getFearCount(),
                        entity.getDisgustCount(),
                        entity.getSurpriseCount()
                ),
                entity.getSummary(),
                entity.getRetryCount(),
                shanghaiUpdated
        );
    }
}

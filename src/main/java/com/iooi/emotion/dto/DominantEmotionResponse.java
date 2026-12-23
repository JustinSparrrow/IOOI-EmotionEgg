package com.iooi.emotion.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/**
 * 情绪众数趋势统计响应体（对应 {@code GET /api/emotions/dominant}）。
 *
 * <p>示例 JSON：{@code { "data": { "2026-12": { "emotion_label": "happy" } } }}
 */
public record DominantEmotionResponse(
        Map<String, EmotionBucket> data
) {
    /**
     * 单个时间分桶内的主导（众数）情绪。
     */
    public record EmotionBucket(
            @JsonProperty("emotion_label")
            String emotionLabel
    ) {}
}

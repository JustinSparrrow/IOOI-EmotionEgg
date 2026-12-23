package com.iooi.emotion.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.emotion.entity.EmotionInteractionEntity;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/**
 * 单条情绪交互明细展示响应体（所有时间统一按 {@code Asia/Shanghai} 偏移量展示）。
 */
public record EmotionItemResponse(
        Long id,

        @JsonProperty("device_id")
        Long deviceId,

        @JsonProperty("event_id")
        String eventId,

        @JsonProperty("occurred_at")
        OffsetDateTime occurredAt,

        @JsonProperty("received_at")
        OffsetDateTime receivedAt,

        String text,

        @JsonProperty("emotion_label")
        String emotionLabel,

        String suggestion,

        @JsonProperty("audio_path")
        String audioPath,

        @JsonProperty("video_path")
        String videoPath,

        @JsonProperty("network_state")
        String networkState,

        @JsonProperty("agent_session_key")
        String agentSessionKey,

        @JsonProperty("agent_reply")
        String agentReply
) {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /**
     * 将数据库实体转换为对外展示 DTO，并将时间戳统一转换到东八区视图。
     */
    public static EmotionItemResponse from(EmotionInteractionEntity entity) {
        return new EmotionItemResponse(
                entity.getId(),
                entity.getDeviceId(),
                entity.getEventId(),
                toShanghai(entity.getOccurredAt()),
                toShanghai(entity.getReceivedAt()),
                entity.getText(),
                entity.getEmotionLabel(),
                entity.getSuggestion(),
                entity.getAudioPath(),
                entity.getVideoPath(),
                entity.getNetworkState(),
                entity.getAgentSessionKey(),
                entity.getAgentReply()
        );
    }

    private static OffsetDateTime toShanghai(OffsetDateTime time) {
        return time == null ? null : time.atZoneSameInstant(SHANGHAI).toOffsetDateTime();
    }
}

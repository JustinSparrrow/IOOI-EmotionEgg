package com.iooi.emotion.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/**
 * 硬件设备上报情绪事件的请求体（对应 {@code POST /api/emotion/upload}，请求体总长限制 ≤ 128 KB）。
 */
public record EmotionUploadRequest(
        @JsonProperty("event_id")
        @NotBlank(message = "事件编号 event_id 不能为空")
        @Size(max = 128, message = "event_id 不能超过 128 字符")
        String eventId,

        @JsonProperty("occurred_at")
        @NotNull(message = "事件发生时间 occurred_at 不能为空")
        OffsetDateTime occurredAt,

        @NotBlank(message = "文本内容 text 不能为空")
        @Size(max = 32768, message = "text 长度不能超过 32768 字符")
        String text,

        @JsonProperty("emotion_label")
        @NotBlank(message = "情绪标签 emotion_label 不能为空")
        @Size(max = 32, message = "emotion_label 长度不能超过 32 字符")
        String emotionLabel,

        @Size(max = 16384, message = "suggestion 长度不能超过 16384 字符")
        String suggestion,

        @JsonProperty("audio_path")
        @Size(max = 1024, message = "audio_path 长度不能超过 1024 字符")
        String audioPath,

        @JsonProperty("video_path")
        @Size(max = 1024, message = "video_path 长度不能超过 1024 字符")
        String videoPath,

        @JsonProperty("network_state")
        @Size(max = 32, message = "network_state 长度不能超过 32 字符")
        String networkState
) {}

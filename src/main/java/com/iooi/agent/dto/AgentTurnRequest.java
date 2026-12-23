package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.emotion.dto.EmotionUploadRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/**
 * 硬件设备发起实时陪伴对话的请求体（对应 {@code POST /api/agent/turns}）。
 *
 * <p>在情绪上报事件载荷基础上增加 {@code session_key}，用于标识连续多轮对话会话并绑定分布式租约。
 */
public record AgentTurnRequest(
        @JsonProperty("session_key")
        @NotBlank(message = "会话标识 session_key 不能为空")
        @Size(max = 80, message = "session_key 长度不能超过 80 字符")
        String sessionKey,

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
) {
    /**
     * 转换为情绪事件上报请求，复用 Step 1.5 的并发幂等落库能力。
     */
    public EmotionUploadRequest toEmotionUploadRequest() {
        return new EmotionUploadRequest(
                eventId, occurredAt, text, emotionLabel, suggestion, audioPath, videoPath, networkState
        );
    }
}

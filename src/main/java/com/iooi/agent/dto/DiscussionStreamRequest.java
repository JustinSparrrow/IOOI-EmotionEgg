package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.emotion.dto.EmotionUploadRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/**
 * 发起多小人 SSE 接力讨论（支持 Barge-In 语音随时打断与角色点名）的请求体。
 */
public record DiscussionStreamRequest(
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

        /**
         * 可选显式点名角色 ID（如前端点击某位小人头像）；为空时自动做语音别名匹配与情绪路由。
         */
        @JsonProperty("preferred_speaker")
        @Size(max = 32, message = "preferred_speaker 不能超过 32 字符")
        String preferredSpeaker,

        /**
         * 可选本轮期望接力小人数量（受代码层硬锁上限 <= 3 约束）。
         */
        @JsonProperty("max_speakers")
        Integer maxSpeakers,

        /**
         * 若本轮是用户在中途打断上一轮讨论，传入被中断的代次号以便记录连贯上下文。
         */
        @JsonProperty("interrupted_epoch")
        Long interruptedEpoch,

        @JsonProperty("network_state")
        @Size(max = 32, message = "network_state 长度不能超过 32 字符")
        String networkState,

        /**
         * 是否在每个小人发言后同步调用 SpeechGateway 合成语音并通过 SSE {@code speaker_audio} 下发。
         */
        @JsonProperty("enable_tts")
        Boolean enableTts
) {
    /**
     * 兼容未传 {@code enable_tts} 的 9 参便捷构造器（默认关闭 TTS）。
     */
    public DiscussionStreamRequest(
            String sessionKey,
            String eventId,
            OffsetDateTime occurredAt,
            String text,
            String emotionLabel,
            String preferredSpeaker,
            Integer maxSpeakers,
            Long interruptedEpoch,
            String networkState
    ) {
        this(sessionKey, eventId, occurredAt, text, emotionLabel,
                preferredSpeaker, maxSpeakers, interruptedEpoch, networkState, false);
    }

    public boolean isTtsEnabled() {
        return Boolean.TRUE.equals(enableTts);
    }

    public EmotionUploadRequest toEmotionUploadRequest() {
        return new EmotionUploadRequest(
                eventId, occurredAt, text, emotionLabel, "", "", "", networkState
        );
    }
}

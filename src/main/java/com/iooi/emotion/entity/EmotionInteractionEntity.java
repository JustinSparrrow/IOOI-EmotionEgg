package com.iooi.emotion.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * 情绪交互事件实体（映射 PostgreSQL {@code emotion_interactions} 表）。
 *
 * <p>核心工程语义：
 * <ul>
 *   <li>数据库通过唯一约束 {@code uk_emotion_device_event (device_id, event_id)} 兜底并发幂等；</li>
 *   <li>所有统计与时间展示统一以事件实际发生时间 {@code occurredAt} 为准，而非服务端入库时间 {@code receivedAt}。</li>
 * </ul>
 */
@Entity
@Table(name = "emotion_interactions")
public class EmotionInteractionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    @Column(name = "event_id", nullable = false, length = 128)
    private String eventId;

    @Column(name = "occurred_at", nullable = false)
    private OffsetDateTime occurredAt;

    @Column(name = "received_at", nullable = false)
    private OffsetDateTime receivedAt;

    @Column(name = "text", nullable = false, columnDefinition = "TEXT")
    private String text;

    @Column(name = "emotion_label", nullable = false, length = 16)
    private String emotionLabel;

    @Column(name = "suggestion", nullable = false, columnDefinition = "TEXT")
    private String suggestion = "";

    @Column(name = "audio_path", nullable = false, length = 1024)
    private String audioPath = "";

    @Column(name = "video_path", nullable = false, length = 1024)
    private String videoPath = "";

    @Column(name = "network_state", nullable = false, length = 32)
    private String networkState = "";

    @Column(name = "agent_session_key", nullable = false, length = 80)
    private String agentSessionKey = "";

    @Column(name = "agent_reply", nullable = false, columnDefinition = "TEXT")
    private String agentReply = "";

    protected EmotionInteractionEntity() {
    }

    public EmotionInteractionEntity(
            Long userId,
            Long deviceId,
            String eventId,
            OffsetDateTime occurredAt,
            OffsetDateTime receivedAt,
            String text,
            String emotionLabel,
            String suggestion,
            String audioPath,
            String videoPath,
            String networkState,
            String agentSessionKey
    ) {
        this.userId = userId;
        this.deviceId = deviceId;
        this.eventId = eventId;
        this.occurredAt = occurredAt;
        this.receivedAt = receivedAt;
        this.text = text;
        this.emotionLabel = emotionLabel;
        this.suggestion = suggestion == null ? "" : suggestion;
        this.audioPath = audioPath == null ? "" : audioPath;
        this.videoPath = videoPath == null ? "" : videoPath;
        this.networkState = networkState == null ? "" : networkState;
        this.agentSessionKey = agentSessionKey == null ? "" : agentSessionKey;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Long getDeviceId() {
        return deviceId;
    }

    public String getEventId() {
        return eventId;
    }

    public OffsetDateTime getOccurredAt() {
        return occurredAt;
    }

    public OffsetDateTime getReceivedAt() {
        return receivedAt;
    }

    public String getText() {
        return text;
    }

    public String getEmotionLabel() {
        return emotionLabel;
    }

    public String getSuggestion() {
        return suggestion;
    }

    public String getAudioPath() {
        return audioPath;
    }

    public String getVideoPath() {
        return videoPath;
    }

    public String getNetworkState() {
        return networkState;
    }

    public String getAgentSessionKey() {
        return agentSessionKey;
    }

    public String getAgentReply() {
        return agentReply;
    }

    /**
     * 判断重传事件的核心载荷是否与本条已落库记录完全一致（用于“断网重传幂等”与“篡改重传 409 冲突”判定）。
     *
     * <p>注意：{@code occurredAt} 按物理时刻（{@code Instant}）比较，避免客户端使用不同时区写法
     * （如 {@code +08:00} 与 {@code Z} 表示同一瞬间）被误判为篡改冲突。
     */
    public boolean matchesPayload(
            OffsetDateTime occurredAt,
            String text,
            String emotionLabel,
            String suggestion,
            String audioPath,
            String videoPath,
            String networkState,
            String agentSessionKey
    ) {
        boolean sameTime = this.occurredAt != null
                && occurredAt != null
                && this.occurredAt.toInstant().equals(occurredAt.toInstant());
        return sameTime
                && Objects.equals(this.text, text)
                && Objects.equals(this.emotionLabel, emotionLabel)
                && Objects.equals(this.suggestion, nullToEmpty(suggestion))
                && Objects.equals(this.audioPath, nullToEmpty(audioPath))
                && Objects.equals(this.videoPath, nullToEmpty(videoPath))
                && Objects.equals(this.networkState, nullToEmpty(networkState))
                && Objects.equals(this.agentSessionKey, nullToEmpty(agentSessionKey));
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}

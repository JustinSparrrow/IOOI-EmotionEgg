package com.iooi.agent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * 单次对话运行审计与可靠性状态机实体（映射 {@code agent_runs} 表）。
 *
 * <p>通过静态工厂方法 {@link #completed} 与 {@link #degraded} 锁定业务不变量：
 * <ul>
 *   <li>正常完成（{@code completed}）时 {@code reason} 恒为空字符串；</li>
 *   <li>降级返回（{@code degraded}）时必须显式给出非空降级原因（如 {@code timeout} / {@code safety_guard}）。</li>
 * </ul>
 */
@Entity
@Table(name = "agent_runs")
public class AgentRunEntity {

    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_DEGRADED = "degraded";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "interaction_id", nullable = false, unique = true)
    private Long interactionId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "reason", nullable = false, length = 64)
    private String reason = "";

    @Column(name = "steps", nullable = false)
    private int steps = 1;

    @Column(name = "reply", nullable = false, columnDefinition = "TEXT")
    private String reply;

    @Column(name = "persona", nullable = false, length = 64)
    private String persona;

    @Column(name = "tone", nullable = false, length = 32)
    private String tone;

    @Column(name = "asset_id", nullable = false, length = 64)
    private String assetId;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected AgentRunEntity() {
    }

    private AgentRunEntity(
            Long sessionId,
            Long interactionId,
            Long userId,
            Long deviceId,
            String status,
            String reason,
            int steps,
            String reply,
            String persona,
            String tone,
            String assetId,
            OffsetDateTime createdAt
    ) {
        this.sessionId = sessionId;
        this.interactionId = interactionId;
        this.userId = userId;
        this.deviceId = deviceId;
        this.status = status;
        this.reason = reason;
        this.steps = Math.max(1, steps);
        this.reply = reply;
        this.persona = persona;
        this.tone = tone;
        this.assetId = assetId;
        this.createdAt = createdAt;
    }

    /**
     * 构造正常完成的运行记录。
     */
    public static AgentRunEntity completed(
            Long sessionId,
            Long interactionId,
            Long userId,
            Long deviceId,
            int steps,
            String reply,
            String persona,
            String tone,
            String assetId,
            OffsetDateTime now
    ) {
        return new AgentRunEntity(
                sessionId, interactionId, userId, deviceId,
                STATUS_COMPLETED, "", steps, reply, persona, tone, assetId, now
        );
    }

    /**
     * 构造降级完成的运行记录（强制要求非空降级原因，便于线上排障与监控告警）。
     */
    public static AgentRunEntity degraded(
            Long sessionId,
            Long interactionId,
            Long userId,
            Long deviceId,
            String reason,
            int steps,
            String fallbackReply,
            String persona,
            String tone,
            String safeAssetId,
            OffsetDateTime now
    ) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Degraded agent run must provide a non-blank reason");
        }
        return new AgentRunEntity(
                sessionId, interactionId, userId, deviceId,
                STATUS_DEGRADED, reason.trim(), steps, fallbackReply, persona, tone, safeAssetId, now
        );
    }

    public Long getId() {
        return id;
    }

    public Long getSessionId() {
        return sessionId;
    }

    public Long getInteractionId() {
        return interactionId;
    }

    public Long getUserId() {
        return userId;
    }

    public Long getDeviceId() {
        return deviceId;
    }

    public String getStatus() {
        return status;
    }

    public String getReason() {
        return reason;
    }

    public int getSteps() {
        return steps;
    }

    public String getReply() {
        return reply;
    }

    public String getPersona() {
        return persona;
    }

    public String getTone() {
        return tone;
    }

    public String getAssetId() {
        return assetId;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public boolean isDegraded() {
        return STATUS_DEGRADED.equals(status);
    }
}

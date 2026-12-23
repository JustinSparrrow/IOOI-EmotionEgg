package com.iooi.agent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * 会话短期对话消息实体（映射 {@code agent_messages} 表）。
 *
 * <p>用于给「动态 Prompt 组装器」按会话倒序召回最近 N 轮上下文，保持多轮对话连贯性。
 */
@Entity
@Table(name = "agent_messages")
public class AgentMessageEntity {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "run_id", nullable = false)
    private Long runId;

    @Column(name = "role", nullable = false, length = 16)
    private String role;

    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected AgentMessageEntity() {
    }

    private AgentMessageEntity(Long sessionId, Long runId, String role, String content, OffsetDateTime createdAt) {
        this.sessionId = sessionId;
        this.runId = runId;
        this.role = role;
        this.content = content;
        this.createdAt = createdAt;
    }

    /**
     * 创建用户侧消息记录。
     */
    public static AgentMessageEntity userMessage(Long sessionId, Long runId, String content, OffsetDateTime now) {
        return new AgentMessageEntity(sessionId, runId, ROLE_USER, content, now);
    }

    /**
     * 创建情绪蛋（助手侧）回复消息记录。
     */
    public static AgentMessageEntity assistantMessage(Long sessionId, Long runId, String content, OffsetDateTime now) {
        return new AgentMessageEntity(sessionId, runId, ROLE_ASSISTANT, content, now);
    }

    public Long getId() {
        return id;
    }

    public Long getSessionId() {
        return sessionId;
    }

    public Long getRunId() {
        return runId;
    }

    public String getRole() {
        return role;
    }

    public String getContent() {
        return content;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}

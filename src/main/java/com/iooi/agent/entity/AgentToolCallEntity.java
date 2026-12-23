package com.iooi.agent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * Agent 工具调用隐私审计实体（映射 {@code agent_tool_calls} 表）。
 *
 * <p>隐私设计原则：仅记录工具名、执行结果（{@code ok / error / timeout}）与耗时毫秒数，
 * 刻意不存原始敏感入参或返回值，既满足可观测性排查，又避免隐私数据二次扩散。
 */
@Entity
@Table(name = "agent_tool_calls")
public class AgentToolCallEntity {

    public static final String STATUS_OK = "ok";
    public static final String STATUS_ERROR = "error";
    public static final String STATUS_TIMEOUT = "timeout";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", nullable = false)
    private Long runId;

    @Column(name = "tool_name", nullable = false, length = 64)
    private String toolName;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "duration_ms", nullable = false)
    private int durationMs;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected AgentToolCallEntity() {
    }

    public AgentToolCallEntity(Long runId, String toolName, String status, int durationMs, OffsetDateTime createdAt) {
        if (!STATUS_OK.equals(status) && !STATUS_ERROR.equals(status) && !STATUS_TIMEOUT.equals(status)) {
            throw new IllegalArgumentException("Unsupported tool call status: " + status);
        }
        this.runId = runId;
        this.toolName = toolName;
        this.status = status;
        this.durationMs = Math.max(0, durationMs);
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public Long getRunId() {
        return runId;
    }

    public String getToolName() {
        return toolName;
    }

    public String getStatus() {
        return status;
    }

    public int getDurationMs() {
        return durationMs;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}

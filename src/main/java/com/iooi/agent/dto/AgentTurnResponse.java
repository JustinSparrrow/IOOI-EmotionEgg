package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.entity.AgentRunEntity;
import com.iooi.agent.entity.AgentToolCallEntity;
import com.iooi.agent.service.AgentSessionLeaseManager.ToolAuditRecord;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 陪伴对话与运行审计统一响应体（同时服务 {@code POST /api/agent/turns} 与 {@code GET /api/agent/runs/{id}}）。
 */
public record AgentTurnResponse(
        @JsonProperty("run_id")
        Long runId,

        @JsonProperty("session_id")
        Long sessionId,

        @JsonProperty("interaction_id")
        Long interactionId,

        String status,
        String reason,
        int steps,
        String reply,
        String persona,
        String tone,

        @JsonProperty("asset_id")
        String assetId,

        List<ToolCallItem> tools,

        @JsonProperty("created_at")
        OffsetDateTime createdAt
) {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /**
     * 脱敏工具调用审计条目。
     */
    public record ToolCallItem(
            String name,
            String status,
            @JsonProperty("duration_ms")
            int durationMs
    ) {}

    public static AgentTurnResponse fromAuditRecords(AgentRunEntity run, List<ToolAuditRecord> audits) {
        List<ToolCallItem> items = audits == null
                ? List.of()
                : audits.stream().map(a -> new ToolCallItem(a.name(), a.status(), a.durationMs())).toList();
        return build(run, items);
    }

    public static AgentTurnResponse fromToolEntities(AgentRunEntity run, List<AgentToolCallEntity> entities) {
        List<ToolCallItem> items = entities == null
                ? List.of()
                : entities.stream().map(e -> new ToolCallItem(e.getToolName(), e.getStatus(), e.getDurationMs())).toList();
        return build(run, items);
    }

    private static AgentTurnResponse build(AgentRunEntity run, List<ToolCallItem> items) {
        OffsetDateTime shanghaiCreatedAt = run.getCreatedAt() == null
                ? null
                : run.getCreatedAt().atZoneSameInstant(SHANGHAI).toOffsetDateTime();
        return new AgentTurnResponse(
                run.getId(),
                run.getSessionId(),
                run.getInteractionId(),
                run.getStatus(),
                run.getReason(),
                run.getSteps(),
                run.getReply(),
                run.getPersona(),
                run.getTone(),
                run.getAssetId(),
                items,
                shanghaiCreatedAt
        );
    }
}

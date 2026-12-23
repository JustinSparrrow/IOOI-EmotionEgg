package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.entity.AgentMemoryEntity;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/**
 * 单条长期记忆对外展示响应体（对应 {@code GET/POST /api/agent/memories}）。
 */
public record MemoryItemResponse(
        Long id,

        @JsonProperty("memory_type")
        String memoryType,

        @JsonProperty("source_interaction_id")
        Long sourceInteractionId,

        String content,

        @JsonProperty("expires_at")
        OffsetDateTime expiresAt,

        @JsonProperty("created_at")
        OffsetDateTime createdAt
) {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    public static MemoryItemResponse from(AgentMemoryEntity entity) {
        return new MemoryItemResponse(
                entity.getId(),
                entity.getMemoryType(),
                entity.getSourceInteractionId(),
                entity.getContent(),
                toShanghai(entity.getExpiresAt()),
                toShanghai(entity.getCreatedAt())
        );
    }

    private static OffsetDateTime toShanghai(OffsetDateTime time) {
        return time == null ? null : time.atZoneSameInstant(SHANGHAI).toOffsetDateTime();
    }
}

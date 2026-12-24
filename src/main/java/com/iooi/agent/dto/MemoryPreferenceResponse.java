package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 当前用户的长期记忆隐私开关与向量索引健康概览（对应 {@code GET /api/agent/memory-preference}）。
 */
public record MemoryPreferenceResponse(
        boolean paused,

        @JsonProperty("embedding_provider")
        String embeddingProvider,

        @JsonProperty("embedding_dimension")
        int embeddingDimension,

        @JsonProperty("active_count")
        long activeCount,

        @JsonProperty("embedded_count")
        long embeddedCount
) {}

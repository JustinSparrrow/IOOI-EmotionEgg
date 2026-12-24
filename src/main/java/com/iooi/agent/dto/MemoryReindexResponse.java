package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 历史记忆向量增量回填结果（对应 {@code POST /api/agent/memories/reindex}）。
 */
public record MemoryReindexResponse(
        int scanned,
        int updated,

        @JsonProperty("embedding_provider")
        String embeddingProvider
) {}

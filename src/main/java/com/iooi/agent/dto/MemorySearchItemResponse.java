package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 语义检索或本轮对话唤醒的单条长期记忆响应项（含余弦相似度与召回策略标记）。
 */
public record MemorySearchItemResponse(
        Long id,

        @JsonProperty("memory_type")
        String memoryType,

        String content,

        double similarity,

        String strategy
) {
    public static final String STRATEGY_VECTOR = "vector";
    public static final String STRATEGY_RECENT_FALLBACK = "recent_fallback";
}

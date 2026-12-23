package com.iooi.agent.llm;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 大模型结构化输出的标准响应契约。
 *
 * <p>在线陪伴对话要求模型一次性输出“回复文本 + 人设 + 语气 + 硬件动画编号”，
 * 避免拆成多个 Agent 串行调用拖慢树莓派响应速度。
 */
public record LlmStructuredReply(
        String reply,
        String persona,
        String tone,
        @JsonProperty("asset_id")
        String assetId
) {}

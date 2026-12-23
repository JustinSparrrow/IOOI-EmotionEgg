package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 手动写入一条长期记忆的请求体（对应 {@code POST /api/agent/memories}）。
 *
 * @param interactionId 可选关联的情绪交互 ID（若传入则必须归属当前用户）
 * @param content       记忆正文（例如“喜欢打羽毛球”）
 * @param memoryType    记忆类型，可选 {@code preference}（默认，长期有效）或 {@code episodic}（30 天过期）
 */
public record CreateMemoryRequest(
        @JsonProperty("interaction_id")
        Long interactionId,

        @NotBlank(message = "记忆内容 content 不能为空")
        @Size(max = 2000, message = "记忆内容不能超过 2000 字符")
        String content,

        @JsonProperty("memory_type")
        @Size(max = 16, message = "memory_type 长度不能超过 16 字符")
        String memoryType
) {}

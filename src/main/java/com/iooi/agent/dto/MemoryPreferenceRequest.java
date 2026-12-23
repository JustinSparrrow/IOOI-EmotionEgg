package com.iooi.agent.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 切换自动记忆隐私总开关的请求体（对应 {@code PUT /api/agent/memory-preference}）。
 *
 * @param paused {@code true} 表示暂停自动记忆且对话不再注入历史记忆；{@code false} 表示恢复开启
 */
public record MemoryPreferenceRequest(
        @NotNull(message = "paused 开关不能为空")
        Boolean paused
) {}

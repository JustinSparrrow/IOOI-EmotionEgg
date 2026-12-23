package com.iooi.agent.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 业务层 LLM 网关与限额配置属性（前缀 {@code app.llm}）。
 *
 * @param provider       路由模式：{@code auto} / {@code deepseek} / {@code openai-compatible} / {@code stub}
 * @param timeoutSeconds 单次推理超时预算（秒），与会话租约超时协同控制
 * @param dailyTurnLimit 每用户每日对话轮次上限（0 表示不限，防止硬件异常死循环刷爆 API 余额）
 */
@ConfigurationProperties(prefix = "app.llm")
public record LlmProperties(
        String provider,
        int timeoutSeconds,
        int dailyTurnLimit
) {
    public LlmProperties {
        if (provider == null || provider.isBlank()) {
            provider = "auto";
        }
        if (timeoutSeconds <= 0) {
            timeoutSeconds = 15;
        }
        if (dailyTurnLimit < 0) {
            dailyTurnLimit = 0;
        }
    }
}

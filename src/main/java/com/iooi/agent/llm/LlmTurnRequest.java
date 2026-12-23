package com.iooi.agent.llm;

import java.util.List;

/**
 * 传入 {@link LlmGateway} 的协议无关对话请求模型。
 *
 * @param systemPrompt        经动态组装器实时拼装好的系统提示词
 * @param userMessage         本轮用户表达的原始文本
 * @param emotionLabel        归一化后的 7 类情绪标签
 * @param history             按时间正序排列的近期短期对话历史（可为空）
 * @param toolCallbacks       本轮按需挂载的只读工具列表
 * @param temperatureOverride 可选按角色动态覆盖的采样温度（例如乐乐 0.85 更活泼、怕怕 0.45 更严谨；null 使用默认配置）
 */
public record LlmTurnRequest(
        String systemPrompt,
        String userMessage,
        String emotionLabel,
        List<HistoryMessage> history,
        List<Object> toolCallbacks,
        Double temperatureOverride
) {
    public LlmTurnRequest {
        history = history == null ? List.of() : List.copyOf(history);
        toolCallbacks = toolCallbacks == null ? List.of() : List.copyOf(toolCallbacks);
    }

    /**
     * 兼容单 Agent 场景的 5 参便捷构造器（使用默认全局 temperature）。
     */
    public LlmTurnRequest(
            String systemPrompt,
            String userMessage,
            String emotionLabel,
            List<HistoryMessage> history,
            List<Object> toolCallbacks
    ) {
        this(systemPrompt, userMessage, emotionLabel, history, toolCallbacks, null);
    }

    /**
     * 短期历史消息条目（role 为 {@code user} 或 {@code assistant}）。
     */
    public record HistoryMessage(String role, String content) {}
}

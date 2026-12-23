package com.iooi.agent.llm;

import java.util.List;

/**
 * 传入 {@link LlmGateway} 的协议无关对话请求模型。
 *
 * @param systemPrompt    经 {@link DynamicPromptAssembler} 实时拼装好的系统提示词
 * @param userMessage     本轮用户表达的原始文本
 * @param emotionLabel    归一化后的 7 类情绪标签
 * @param history         按时间正序排列的近期短期对话历史（可为空）
 * @param toolCallbacks   本轮按需挂载的只读工具列表（类型为 Object 以保持端口与具体框架解耦；Spring AI 实现会识别 ToolCallback）
 */
public record LlmTurnRequest(
        String systemPrompt,
        String userMessage,
        String emotionLabel,
        List<HistoryMessage> history,
        List<Object> toolCallbacks
) {
    public LlmTurnRequest {
        history = history == null ? List.of() : List.copyOf(history);
        toolCallbacks = toolCallbacks == null ? List.of() : List.copyOf(toolCallbacks);
    }

    /**
     * 短期历史消息条目（role 为 {@code user} 或 {@code assistant}）。
     */
    public record HistoryMessage(String role, String content) {}
}

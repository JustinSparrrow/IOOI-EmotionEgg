package com.iooi.agent.llm;

import java.util.Optional;

/**
 * 协议无关的大模型调用端口（Hexagonal / Port-Adapter 边界）。
 *
 * <p>业务编排层只依赖本接口，彻底隔离具体 AI 厂商 SDK：
 * <ul>
 *   <li>默认在线实现：{@link SpringAiChatLlmGateway}（基于 Spring AI 2.x，默认连 DeepSeek，兼容所有 OpenAI 协议服务）；</li>
 *   <li>零成本开发/测试实现：{@link StubLlmGateway}（无 API Key 或单测场景离线可用）；</li>
 *   <li>未来扩展：接入 Anthropic / Gemini 原生协议时只需新增一个实现类，业务编排代码零改动。</li>
 * </ul>
 */
public interface LlmGateway {

    /**
     * 执行一轮陪伴对话生成，返回结构化结果；若超时、上游异常或输出不合法则抛出 {@link LlmInvocationException}。
     */
    LlmStructuredReply generateCompanionReply(LlmTurnRequest request);

    /**
     * 执行一次轻量级后台 JSON 文本补全（用于异步长期记忆提炼等非对话任务）。
     *
     * <p>默认返回 {@link Optional#empty()}，保持对 Stub 与自定义测试桩的 100% 兼容。
     */
    default Optional<String> completeJsonPrompt(String systemPrompt, String userContent, double temperature) {
        return Optional.empty();
    }

    /**
     * 返回当前启用的模型提供方名称（用于日志与可观测性追踪）。
     */
    String providerName();
}

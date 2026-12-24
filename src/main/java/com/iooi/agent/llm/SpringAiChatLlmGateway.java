package com.iooi.agent.llm;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import tools.jackson.databind.ObjectMapper;

/**
 * 基于 Spring AI 2.x {@link ChatClient} 的大模型网关实现。
 *
 * <p>默认对接 DeepSeek 官方 OpenAI 兼容接口（{@code https://api.deepseek.com}），
 * 只需修改 {@code LLM_BASE_URL / LLM_API_KEY / LLM_MODEL} 环境变量即可平滑切换到通义千问、硅基流动或本地 Ollama。
 */
public class SpringAiChatLlmGateway implements LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(SpringAiChatLlmGateway.class);
    private static final String DEFAULT_PERSONA = "cheerful_egg";
    private static final String DEFAULT_TONE = "warm";

    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final String providerLabel;

    public SpringAiChatLlmGateway(ChatClient chatClient, ObjectMapper objectMapper, String providerLabel) {
        this.chatClient = chatClient;
        this.objectMapper = objectMapper;
        this.providerLabel = providerLabel;
    }

    @Override
    public LlmStructuredReply generateCompanionReply(LlmTurnRequest request) {
        try {
            ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                    .system(request.systemPrompt());

            // 1. 注入按时间正序排列的短期多轮历史消息
            List<Message> historyMessages = toSpringAiMessages(request.history());
            if (!historyMessages.isEmpty()) {
                spec = spec.messages(historyMessages);
            }

            // 2. 按需挂载只读 @Tool 对象（Spring AI 2.1.1 推荐的 .tools(...) 写法，无过时警告）
            if (!request.toolCallbacks().isEmpty()) {
                spec = spec.tools(request.toolCallbacks().toArray());
            }

            // 3. 按角色动态覆盖 Spring AI ChatOptions（如乐乐 0.85 更活泼、怕怕 0.45 更严谨，跨厂商通用）
            if (request.temperatureOverride() != null) {
                spec = spec.options(ChatOptions.builder().temperature(request.temperatureOverride()));
            }

            // 4. 发送本轮用户输入并获取原始模型回复
            String rawContent = spec.user(request.userMessage())
                    .call()
                    .content();

            return parseStructuredReply(rawContent, request.emotionLabel());
        } catch (LlmInvocationException ex) {
            throw ex;
        } catch (Exception ex) {
            if (isTimeoutCause(ex)) {
                throw new LlmInvocationException(
                        LlmInvocationException.REASON_TIMEOUT,
                        "大模型调用超时: " + ex.getMessage(),
                        ex
                );
            }
            throw new LlmInvocationException(
                    LlmInvocationException.REASON_PROVIDER_ERROR,
                    "大模型上游调用失败: " + ex.getMessage(),
                    ex
            );
        }
    }

    @Override
    public Optional<String> completeJsonPrompt(String systemPrompt, String userContent, double temperature) {
        try {
            String rawContent = chatClient.prompt()
                    .system(systemPrompt)
                    .options(ChatOptions.builder().temperature(temperature))
                    .user(userContent)
                    .call()
                    .content();
            if (rawContent == null || rawContent.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(stripMarkdownCodeFence(rawContent));
        } catch (Exception ex) {
            log.warn("Background JSON prompt completion failed (provider={}): {}", providerLabel, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public String providerName() {
        return providerLabel;
    }

    /**
     * 解析并校验模型返回的 JSON 文本（兼容大模型常见的 {@code ```json ... ```} Markdown 围栏包裹）。
     *
     * <p>若内容为空、JSON 破损或缺少核心 {@code reply} 字段，抛出 {@code invalid_output} 异常触发降级；
     * 若 {@code asset_id} 发生幻觉不在白名单内，自动回落到当前情绪对应的合法安全动画。
     */
    LlmStructuredReply parseStructuredReply(String rawContent, String emotionLabel) {
        if (rawContent == null || rawContent.isBlank()) {
            throw new LlmInvocationException(
                    LlmInvocationException.REASON_INVALID_OUTPUT, "模型返回内容为空", null);
        }

        String cleanedJson = stripMarkdownCodeFence(rawContent);
        LlmStructuredReply parsed;
        try {
            parsed = objectMapper.readValue(cleanedJson, LlmStructuredReply.class);
        } catch (Exception ex) {
            String preview = rawContent.replaceAll("\\s+", " ").trim();
            if (preview.length() > 140) {
                preview = preview.substring(0, 140) + "…";
            }
            log.warn("Failed to parse LLM JSON reply (provider={}, rawPreview={}): {}",
                    providerLabel, preview, ex.getMessage());
            throw new LlmInvocationException(
                    LlmInvocationException.REASON_INVALID_OUTPUT,
                    "模型返回非合法 JSON 格式",
                    ex
            );
        }

        if (parsed == null || parsed.reply() == null || parsed.reply().isBlank()) {
            throw new LlmInvocationException(
                    LlmInvocationException.REASON_INVALID_OUTPUT,
                    "模型返回 JSON 缺少有效的 reply 字段",
                    null
            );
        }

        String persona = isBlank(parsed.persona()) ? DEFAULT_PERSONA : parsed.persona().trim();
        String tone = isBlank(parsed.tone()) ? DEFAULT_TONE : parsed.tone().trim();
        String safeAsset = HardwareAssetWhitelist.sanitizeOrFallback(parsed.assetId(), emotionLabel);

        return new LlmStructuredReply(parsed.reply().trim(), persona, tone, safeAsset);
    }

    /**
     * 去除模型可能附带的 Markdown 代码块围栏，提取最外层 JSON 对象。
     */
    private String stripMarkdownCodeFence(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
            trimmed = trimmed.trim();
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1);
        }
        return trimmed;
    }

    private List<Message> toSpringAiMessages(List<LlmTurnRequest.HistoryMessage> history) {
        List<Message> result = new ArrayList<>(history.size());
        for (LlmTurnRequest.HistoryMessage msg : history) {
            if (msg == null || isBlank(msg.content())) {
                continue;
            }
            if ("assistant".equalsIgnoreCase(msg.role())) {
                result.add(new AssistantMessage(msg.content()));
            } else {
                result.add(new UserMessage(msg.content()));
            }
        }
        return result;
    }

    private boolean isTimeoutCause(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof SocketTimeoutException || cursor instanceof TimeoutException) {
                return true;
            }
            if (cursor.getMessage() != null && cursor.getMessage().toLowerCase().contains("timed out")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

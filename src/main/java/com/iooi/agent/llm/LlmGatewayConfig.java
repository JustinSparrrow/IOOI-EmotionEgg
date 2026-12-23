package com.iooi.agent.llm;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * 大模型网关自动路由装配配置。
 *
 * <p>路由策略：
 * <ul>
 *   <li>{@code app.llm.provider = stub}：强制使用本地零成本 {@link StubLlmGateway}；</li>
 *   <li>{@code app.llm.provider = auto}（默认）：检测到真实 {@code LLM_API_KEY} 自动启用 Spring AI DeepSeek，
 *       未配置 Key 时自动降级到本地 {@link StubLlmGateway}，保障新环境与单测开箱即跑；</li>
 *   <li>{@code app.llm.provider = deepseek / openai-compatible}：显式启用 Spring AI {@link ChatClient}。</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(LlmProperties.class)
public class LlmGatewayConfig {

    private static final Logger log = LoggerFactory.getLogger(LlmGatewayConfig.class);
    private static final String PLACEHOLDER_KEY = "not-configured";

    @Bean
    public LlmGateway llmGateway(
            LlmProperties properties,
            @Value("${spring.ai.openai.api-key:not-configured}") String openAiApiKey,
            @Value("${spring.ai.openai.chat.options.model:deepseek-chat}") String modelName,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            ObjectMapper objectMapper
    ) {
        String mode = properties.provider().trim().toLowerCase(Locale.ROOT);
        boolean hasRealKey = openAiApiKey != null
                && !openAiApiKey.isBlank()
                && !PLACEHOLDER_KEY.equalsIgnoreCase(openAiApiKey.trim());

        if ("stub".equals(mode)) {
            log.info("LLM Gateway initialized in STUB mode (app.llm.provider=stub)");
            return new StubLlmGateway();
        }

        if ("auto".equals(mode) && !hasRealKey) {
            log.info("LLM Gateway initialized in STUB mode (no real LLM_API_KEY configured; set LLM_API_KEY to enable DeepSeek)");
            return new StubLlmGateway();
        }

        if ("auto".equals(mode) || "deepseek".equals(mode) || "openai-compatible".equals(mode)) {
            ChatClient.Builder builder = chatClientBuilderProvider.getIfAvailable();
            if (builder == null) {
                throw new IllegalStateException(
                        "Spring AI ChatClient.Builder is unavailable; check spring-ai-starter-model-openai configuration");
            }
            if (!hasRealKey) {
                throw new IllegalStateException(
                        "app.llm.provider=" + mode + " requires a real LLM_API_KEY environment variable");
            }
            String providerLabel = "deepseek".equals(mode) ? "deepseek:" + modelName : "openai-compatible:" + modelName;
            log.info("LLM Gateway initialized via Spring AI ChatClient (provider={})", providerLabel);
            return new SpringAiChatLlmGateway(builder.build(), objectMapper, providerLabel);
        }

        throw new IllegalStateException("Unsupported app.llm.provider: " + properties.provider());
    }
}

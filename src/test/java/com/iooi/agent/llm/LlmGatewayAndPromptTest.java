package com.iooi.agent.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

/**
 * Step 2.2 核心组件单元测试：
 * 覆盖硬件动画白名单守卫、动态 Prompt 组装器、本地 Stub 网关、Spring AI JSON 容错解析与多协议装配路由。
 */
class LlmGatewayAndPromptTest {

    private final DynamicPromptAssembler promptAssembler = new DynamicPromptAssembler();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void hardwareAssetWhitelistSanitizesHallucinatedAnimations() {
        assertThat(HardwareAssetWhitelist.isAllowed("anim_happy_jump")).isTrue();
        assertThat(HardwareAssetWhitelist.isAllowed("anim_fly_to_mars")).isFalse();

        // 模型幻觉出不存在的动画编号时，自动兜底到当前情绪对应的安全动画
        assertThat(HardwareAssetWhitelist.sanitizeOrFallback("anim_fly_to_mars", "sad"))
                .isEqualTo("anim_hug_warm");
        assertThat(HardwareAssetWhitelist.sanitizeOrFallback("anim_curious_tilt", "happy"))
                .isEqualTo("anim_curious_tilt");
    }

    @Test
    void dynamicPromptAssemblerInjectsEmotionStrategyMemoryPrivacyAndOptionalTools() {
        // 1. 记忆未暂停 + 挂载只读工具
        String promptWithMemory = promptAssembler.assembleSystemPrompt(
                "sad",
                false,
                List.of("喜欢打羽毛球", "下周有数学期末考"),
                List.of("query_recent_emotions")
        );
        assertThat(promptWithMemory)
                .contains("anim_hug_warm")
                .contains("优先共情与陪伴")
                .contains("喜欢打羽毛球")
                .contains("query_recent_emotions");

        // 2. 用户开启隐私暂停（memoryPaused = true）+ 无工具：绝不能泄露任何记忆文本，也不浪费工具 Token
        String promptPaused = promptAssembler.assembleSystemPrompt(
                "happy",
                true,
                List.of("敏感隐私记忆不应出现"),
                List.of()
        );
        assertThat(promptPaused)
                .contains("一起分享喜悦")
                .doesNotContain("敏感隐私记忆不应出现")
                .doesNotContain("可用只读工具");
    }

    @Test
    void stubLlmGatewayProducesValidWhitelistedReplyForAllEmotions() {
        StubLlmGateway stub = new StubLlmGateway();
        for (String emotion : List.of("happy", "sad", "angry", "neutral", "fear", "disgust", "surprise")) {
            LlmStructuredReply reply = stub.generateCompanionReply(
                    new LlmTurnRequest("sys", "你好", emotion, List.of(), List.of())
            );
            assertThat(reply.reply()).isNotBlank();
            assertThat(reply.persona()).isNotBlank();
            assertThat(reply.tone()).isNotBlank();
            assertThat(HardwareAssetWhitelist.isAllowed(reply.assetId())).isTrue();
        }
    }

    @Test
    void springAiGatewayParsesMarkdownFencedJsonAndSanitizesBadAsset() {
        SpringAiChatLlmGateway gateway = new SpringAiChatLlmGateway(
                mock(ChatClient.class), objectMapper, "deepseek:deepseek-chat"
        );

        // 兼容模型用 ```json ... ``` 包裹响应，同时拦截幻觉动画名
        String fenced = """
                ```json
                {
                  "reply": "考满分太厉害啦！",
                  "persona": "cheerful_egg",
                  "tone": "warm",
                  "asset_id": "anim_not_exists"
                }
                ```
                """;
        LlmStructuredReply parsed = gateway.parseStructuredReply(fenced, "happy");
        assertThat(parsed.reply()).isEqualTo("考满分太厉害啦！");
        assertThat(parsed.assetId()).isEqualTo("anim_happy_jump");

        // 非法 JSON 或缺少 reply 字段时抛出 invalid_output 降级异常
        assertThatThrownBy(() -> gateway.parseStructuredReply("这不是JSON", "happy"))
                .isInstanceOf(LlmInvocationException.class)
                .extracting("reason")
                .isEqualTo(LlmInvocationException.REASON_INVALID_OUTPUT);

        assertThatThrownBy(() -> gateway.parseStructuredReply("{\"reply\":\"   \"}", "happy"))
                .isInstanceOf(LlmInvocationException.class)
                .extracting("reason")
                .isEqualTo(LlmInvocationException.REASON_INVALID_OUTPUT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void configRoutesBetweenStubAndSpringAiBasedOnProviderAndApiKey() {
        LlmGatewayConfig config = new LlmGatewayConfig();
        ObjectProvider<ChatClient.Builder> builderProvider = mock(ObjectProvider.class);
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(mock(ChatClient.class));
        when(builderProvider.getIfAvailable()).thenReturn(builder);

        // 1. auto 模式无真实 Key -> 自动降级本地 Stub
        LlmGateway autoWithoutKey = config.llmGateway(
                new LlmProperties("auto", 15, 100), "not-configured", "deepseek-chat", builderProvider, objectMapper
        );
        assertThat(autoWithoutKey.providerName()).isEqualTo("stub");

        // 2. auto 模式有真实 Key -> 自动走 Spring AI DeepSeek
        LlmGateway autoWithKey = config.llmGateway(
                new LlmProperties("auto", 15, 100), "sk-real-deepseek-key", "deepseek-chat", builderProvider, objectMapper
        );
        assertThat(autoWithKey.providerName()).isEqualTo("openai-compatible:deepseek-chat");

        // 3. 显式 stub 模式即使有 Key 也不走外网
        LlmGateway forcedStub = config.llmGateway(
                new LlmProperties("stub", 15, 100), "sk-real-deepseek-key", "deepseek-chat", builderProvider, objectMapper
        );
        assertThat(forcedStub.providerName()).isEqualTo("stub");
    }
}

package com.iooi.agent.llm;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * 动态 Prompt 组装器（从外部 {@code classpath:prompts/} 模板文件加载，彻底告别代码硬编码 Prompt）。
 *
 * <p>模板目录结构：
 * <ul>
 *   <li>{@code prompts/companion-base.txt}：固定底座与 JSON 输出契约（含 {@code {{allowed_assets}}} 占位符）</li>
 *   <li>{@code prompts/strategies/{emotion}.txt}：7 类情绪对应的动态陪伴策略块，调语气只需改 txt 文件</li>
 * </ul>
 */
@Component
public class DynamicPromptAssembler {

    private static final String BASE_TEMPLATE_PATH = "prompts/companion-base.txt";
    private static final List<String> SUPPORTED_STRATEGIES = List.of(
            "happy", "sad", "angry", "fear", "disgust", "surprise", "neutral"
    );

    private final String basePromptTemplate;
    private final Map<String, String> strategyTemplates;

    public DynamicPromptAssembler() {
        this.basePromptTemplate = loadClasspathText(BASE_TEMPLATE_PATH);
        Map<String, String> loaded = new HashMap<>();
        for (String emotion : SUPPORTED_STRATEGIES) {
            loaded.put(emotion, loadClasspathText("prompts/strategies/" + emotion + ".txt"));
        }
        this.strategyTemplates = Map.copyOf(loaded);
    }

    /**
     * 按当前上下文动态拼装 System Prompt：外部底座模板 + 情绪策略文件 + 长期记忆（尊重隐私开关）+ 可选工具说明。
     */
    public String assembleSystemPrompt(
            String emotionLabel,
            boolean memoryPaused,
            List<String> memories,
            List<String> toolNames
    ) {
        StringBuilder sb = new StringBuilder(1024);

        // 1. 外部固定底座模板（将硬件动画白名单动态渲染进占位符）
        String renderedBase = basePromptTemplate.replace(
                "{{allowed_assets}}",
                String.join(", ", HardwareAssetWhitelist.ORDERED_ASSETS)
        );
        sb.append(renderedBase.trim()).append("\n\n");

        // 2. 动态加载对应情绪策略文件块
        sb.append("【当前情绪陪伴策略】\n");
        sb.append(resolveEmotionStrategy(emotionLabel)).append("\n\n");

        // 3. 按隐私开关动态注入长期记忆块
        if (!memoryPaused && memories != null && !memories.isEmpty()) {
            sb.append("【关于用户的长期记忆（自然融入，不要生硬复述）】\n");
            for (String memory : memories) {
                if (memory != null && !memory.isBlank()) {
                    sb.append("- ").append(memory.trim()).append("\n");
                }
            }
            sb.append("\n");
        }

        // 4. 按需挂载只读工具说明
        if (toolNames != null && !toolNames.isEmpty()) {
            sb.append("【可用只读工具】\n");
            sb.append("你已获得以下只读工具权限：")
                    .append(String.join(", ", toolNames))
                    .append("。仅当用户询问历史情绪规律或过往记录时再调用，不要无故调用。\n");
        }

        return sb.toString().trim();
    }

    private String resolveEmotionStrategy(String emotionLabel) {
        String key = emotionLabel == null ? "neutral" : emotionLabel.trim().toLowerCase(Locale.ROOT);
        return strategyTemplates.getOrDefault(key, strategyTemplates.get("neutral"));
    }

    private String loadClasspathText(String path) {
        ClassPathResource resource = new ClassPathResource(path);
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load prompt template from classpath: " + path, ex);
        }
    }
}

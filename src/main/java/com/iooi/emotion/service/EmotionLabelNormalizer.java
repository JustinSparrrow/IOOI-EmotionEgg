package com.iooi.emotion.service;

import com.iooi.common.web.ApiException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 统一 7 类情绪标签归一化器（对应 docs/API.md §1.4）。
 *
 * <p>标准集合：{@code happy}、{@code sad}、{@code angry}、{@code neutral}、{@code fear}、{@code disgust}、{@code surprise}；
 * 兼容别名（忽略大小写与前后空格）：{@code calm → neutral}、{@code disgusted → disgust}。
 */
public final class EmotionLabelNormalizer {

    public static final Set<String> CANONICAL_LABELS = Set.of(
            "happy", "sad", "angry", "neutral", "fear", "disgust", "surprise"
    );

    private static final Map<String, String> ALIASES = Map.of(
            "calm", "neutral",
            "disgusted", "disgust"
    );

    private EmotionLabelNormalizer() {
    }

    /**
     * 将输入标签归一化为标准 7 类之一；若为空或不在允许集合内则抛出 400 Bad Request。
     */
    public static String normalize(String rawLabel) {
        if (rawLabel == null || rawLabel.isBlank()) {
            throw ApiException.badRequest("情绪标签不能为空");
        }
        String lowered = rawLabel.trim().toLowerCase(Locale.ROOT);
        String mapped = ALIASES.getOrDefault(lowered, lowered);
        if (!CANONICAL_LABELS.contains(mapped)) {
            throw ApiException.badRequest("不支持的情绪标签: " + rawLabel.trim());
        }
        return mapped;
    }
}

package com.iooi.agent.llm;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 树莓派情绪蛋硬件动画资源白名单守卫。
 *
 * <p>为什么必须做白名单校验？
 * 大模型偶尔会产生“幻觉”，吐出硬件根本不存在的动画编号（例如 {@code anim_super_dance}）。
 * 本守卫同时承担两重职责：
 * <ol>
 *   <li>把合法枚举列表直接注入动态 Prompt，前置降低模型幻觉概率；</li>
 *   <li>对模型返回的 {@code asset_id} 做严格白名单兜底，确保发给树莓派的指令 100% 安全可执行。</li>
 * </ol>
 */
public final class HardwareAssetWhitelist {

    public static final String ANIM_HAPPY_JUMP = "anim_happy_jump";
    public static final String ANIM_HUG_WARM = "anim_hug_warm";
    public static final String ANIM_CALM_BREATHE = "anim_calm_breathe";
    public static final String ANIM_IDLE = "anim_idle";
    public static final String ANIM_CURIOUS_TILT = "anim_curious_tilt";
    public static final String ANIM_GENTLE_NOD = "anim_gentle_nod";
    public static final String ANIM_SOFT_GLOW = "anim_soft_glow";

    public static final List<String> ORDERED_ASSETS = List.of(
            ANIM_HAPPY_JUMP,
            ANIM_HUG_WARM,
            ANIM_CALM_BREATHE,
            ANIM_IDLE,
            ANIM_CURIOUS_TILT,
            ANIM_GENTLE_NOD,
            ANIM_SOFT_GLOW
    );

    private static final Set<String> ALLOWED = Set.copyOf(ORDERED_ASSETS);

    private HardwareAssetWhitelist() {
    }

    /**
     * 判断动画 ID 是否属于硬件白名单。
     */
    public static boolean isAllowed(String assetId) {
        return assetId != null && ALLOWED.contains(assetId.trim());
    }

    /**
     * 按归一化后的 7 类情绪返回最贴切的默认白名单动画（用于降级或兜底）。
     */
    public static String safeAssetForEmotion(String emotionLabel) {
        if (emotionLabel == null) {
            return ANIM_IDLE;
        }
        return switch (emotionLabel.trim().toLowerCase(Locale.ROOT)) {
            case "happy" -> ANIM_HAPPY_JUMP;
            case "sad", "fear" -> ANIM_HUG_WARM;
            case "angry", "disgust" -> ANIM_CALM_BREATHE;
            case "surprise" -> ANIM_CURIOUS_TILT;
            case "neutral" -> ANIM_GENTLE_NOD;
            default -> ANIM_IDLE;
        };
    }

    /**
     * 若模型返回的动画 ID 合法则采用；否则自动回落到对应情绪的安全动画，绝不放行非法硬件指令。
     */
    public static String sanitizeOrFallback(String rawAssetId, String emotionLabel) {
        if (isAllowed(rawAssetId)) {
            return rawAssetId.trim();
        }
        return safeAssetForEmotion(emotionLabel);
    }
}

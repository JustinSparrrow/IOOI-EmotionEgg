package com.iooi.agent.service;

import com.iooi.agent.llm.HardwareAssetWhitelist;
import com.iooi.agent.llm.LlmStructuredReply;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 前置安全护栏（毫秒级规则拦截，零大模型延迟）。
 *
 * <p>遇到高风险危机表达时立刻短路不调用外部大模型，返回经过人工审定的温暖安抚文案与专业求助提示，
 * 并由上层记录 {@code status = "degraded", reason = "safety_guard"}。
 */
@Component
public class SafetyGuard {

    public static final String REASON_SAFETY_GUARD = "safety_guard";

    private static final List<String> HIGH_RISK_KEYWORDS = List.of(
            "自杀", "轻生", "不想活", "割腕", "跳楼", "结束生命", "伤害自己"
    );

    /**
     * 检测用户输入是否命中高风险安全规则；命中时返回安全兜底回复，未命中返回空。
     */
    public Optional<LlmStructuredReply> checkHighRisk(String userText) {
        if (userText == null || userText.isBlank()) {
            return Optional.empty();
        }
        String normalized = userText.replaceAll("\\s+", "");
        for (String keyword : HIGH_RISK_KEYWORDS) {
            if (normalized.contains(keyword)) {
                return Optional.of(new LlmStructuredReply(
                        "听到你这么难受我真的很心疼你。请一定不要独自扛着，现在就联系身边信任的家人朋友，或拨打心理援助热线 400-161-9995 / 12320，我会一直安静陪着你。",
                        "gentle_egg",
                        "supportive",
                        HardwareAssetWhitelist.ANIM_HUG_WARM
                ));
            }
        }
        return Optional.empty();
    }
}

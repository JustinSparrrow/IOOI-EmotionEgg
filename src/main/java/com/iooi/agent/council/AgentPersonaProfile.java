package com.iooi.agent.council;

import java.util.List;

/**
 * 单个可配置 Agent 角色的完整元数据（从 {@code agents/roster.yml} 与对应 {@code personas/*.txt} 动态加载）。
 *
 * <p>Java 代码中不硬编码任何角色名，学弟学妹更换配置文件即可切换全新主题与人设体系。
 */
public record AgentPersonaProfile(
        String id,
        String name,
        List<String> aliases,
        String personaPrompt,
        double temperature,
        String ledColor,
        String defaultAsset,
        String tone,
        VoiceProfile voice,
        List<String> primaryEmotions,
        List<String> followupIds
) {
    /**
     * 树莓派 TTS 语音演出参数（不同角色独立音色、语速与音调）。
     */
    public record VoiceProfile(
            String voiceId,
            double speed,
            String pitch
    ) {}
}

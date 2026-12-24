package com.iooi.agent.council;

import java.util.List;

/**
 * 单个可配置 Agent 角色的完整元数据（支持从 {@code agents/roster.yml} 启动加载及管理界面热更新持久化）。
 *
 * <p>Java 代码中不硬编码任何角色名，通过配置文件或可视化管理界面即可增删角色、改写人设 Prompt、调整音色克隆样本。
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
     * 树莓派 / 网页 TTS 语音演出与 5 秒音色克隆参数。
     *
     * @param voiceId        预设音色标识（如 Edge-TTS 的 {@code zh-CN-XiaoxiaoNeural}）
     * @param speed          语速倍率（如 0.8 ~ 1.3）
     * @param pitch          音调微调（如 {@code +2st} / {@code -1st}）
     * @param referenceAudio 可选本地 5~15 秒参考干声路径（上传后供 CosyVoice 2 / Fish-Speech 零样本克隆使用）
     */
    public record VoiceProfile(
            String voiceId,
            double speed,
            String pitch,
            String referenceAudio
    ) {
        public VoiceProfile(String voiceId, double speed, String pitch) {
            this(voiceId, speed, pitch, "");
        }
    }
}

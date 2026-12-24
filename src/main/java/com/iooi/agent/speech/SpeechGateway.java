package com.iooi.agent.speech;

import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import java.util.Optional;

/**
 * 协议无关的语音能力端口（统一封装「语音转文字 + 声学情绪识别」与「自定义音色情绪 TTS」）。
 *
 * <p>Java 业务编排层只依赖本接口，彻底与 PyTorch / SenseVoice / CosyVoice / Edge-TTS 解耦。
 */
public interface SpeechGateway {

    /**
     * 音频转文字并识别声学情绪（对接 SenseVoice-Small 等合一模型）。
     */
    TranscriptionResult transcribeAndDetectEmotion(byte[] audioBytes, String filename, String contentType);

    /**
     * 按角色音色配置（含 5 秒参考干声克隆路径）与当前情绪/语气合成语音字节。
     *
     * <p>若语音微服务未启动或合成失败，返回 {@link Optional#empty()}，确保文字与动画主链路永不中断。
     */
    Optional<SynthesizedAudio> synthesize(String text, VoiceProfile voice, String emotionLabel, String tone);

    /**
     * 预提取参考干声的持久化声纹向量（{@code .spk.pt}），供声纹库长期复用。
     * 若语音服务暂未启动，返回 {@link Optional#empty()}，待首次合成时自动补提取。
     */
    default Optional<String> extractVoiceprint(String referenceAudioPath) {
        return Optional.empty();
    }

    String providerName();

    /**
     * ASR + 声学情绪识别结果。
     */
    record TranscriptionResult(
            String text,
            String emotionLabel,
            double confidence,
            String engine
    ) {}

    /**
     * TTS 合成音频结果。
     */
    record SynthesizedAudio(
            byte[] audioBytes,
            String contentType,
            String engine
    ) {}
}

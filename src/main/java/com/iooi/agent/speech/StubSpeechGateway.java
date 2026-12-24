package com.iooi.agent.speech;

import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.common.web.ApiException;
import java.util.Optional;

/**
 * 关闭外部语音微服务时的离线占位实现（单测或纯文本模式零依赖运行）。
 */
public class StubSpeechGateway implements SpeechGateway {

    @Override
    public TranscriptionResult transcribeAndDetectEmotion(byte[] audioBytes, String filename, String contentType) {
        throw ApiException.serviceUnavailable("当前语音模式为 stub，请启动本地语音微服务并设置 SPEECH_PROVIDER=http", 2);
    }

    @Override
    public Optional<SynthesizedAudio> synthesize(String text, VoiceProfile voice, String emotionLabel, String tone) {
        return Optional.empty();
    }

    @Override
    public String providerName() {
        return "stub";
    }
}

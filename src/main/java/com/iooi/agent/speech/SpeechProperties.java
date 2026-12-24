package com.iooi.agent.speech;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 本地语音微服务网关配置属性（前缀 {@code app.speech}）。
 *
 * @param provider       路由模式：{@code http}（连接本地 Python 语音微服务）或 {@code stub}
 * @param baseUrl        Python 语音微服务地址（默认 {@code http://127.0.0.1:18090}）
 * @param timeoutSeconds 单次 ASR / TTS 请求超时秒数
 */
@ConfigurationProperties(prefix = "app.speech")
public record SpeechProperties(
        String provider,
        String baseUrl,
        int timeoutSeconds
) {
    public SpeechProperties {
        if (provider == null || provider.isBlank()) {
            provider = "http";
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "http://127.0.0.1:18090";
        }
        if (timeoutSeconds <= 0) {
            timeoutSeconds = 60;
        }
    }
}

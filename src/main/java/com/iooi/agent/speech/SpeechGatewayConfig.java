package com.iooi.agent.speech;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 语音网关装配配置。
 */
@Configuration
@EnableConfigurationProperties(SpeechProperties.class)
public class SpeechGatewayConfig {

    private static final Logger log = LoggerFactory.getLogger(SpeechGatewayConfig.class);

    @Bean
    public SpeechGateway speechGateway(SpeechProperties properties) {
        String mode = properties.provider().trim().toLowerCase(Locale.ROOT);
        if ("stub".equals(mode)) {
            log.info("Speech Gateway initialized in STUB mode");
            return new StubSpeechGateway();
        }
        log.info("Speech Gateway initialized via HTTP microservice ({})", properties.baseUrl());
        return new HttpSpeechServiceGateway(properties);
    }
}

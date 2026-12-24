package com.iooi.agent.embedding;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 文本向量化网关自动装配配置。
 *
 * <p>路由策略：
 * <ul>
 *   <li>{@code app.embedding.provider = http}（默认）：对接本地 Python 微服务 {@code POST /embed}（CPU 零显存）；</li>
 *   <li>{@code app.embedding.provider = openai-compatible}：对接外部兼容 OpenAI 的 {@code /v1/embeddings}；</li>
 *   <li>{@code app.embedding.provider = stub}：启用离线确定性哈希向量（用于无外部依赖的测试与演练）。</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(EmbeddingProperties.class)
public class EmbeddingGatewayConfig {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingGatewayConfig.class);

    @Bean
    public EmbeddingGateway embeddingGateway(EmbeddingProperties properties) {
        String mode = properties.provider().trim().toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "stub" -> {
                log.info("Embedding Gateway initialized in STUB mode (dim={})", properties.dimension());
                yield new StubEmbeddingGateway(properties.dimension());
            }
            case "openai-compatible" -> {
                log.info("Embedding Gateway initialized via OpenAI-compatible API (baseUrl={}, model={}, dim={})",
                        properties.baseUrl(), properties.model(), properties.dimension());
                yield new OpenAiCompatibleEmbeddingGateway(properties);
            }
            default -> {
                log.info("Embedding Gateway initialized via local HTTP microservice ({}/embed, dim={})",
                        properties.baseUrl(), properties.dimension());
                yield new HttpEmbeddingGateway(properties);
            }
        };
    }
}

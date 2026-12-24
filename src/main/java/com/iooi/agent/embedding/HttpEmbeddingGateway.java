package com.iooi.agent.embedding;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * 基于 HTTP RestClient 对接本地 Python 微服务 {@code POST /embed} 的向量化网关。
 *
 * <p>复用本地 {@code scripts/voice_service} 进程在 CPU 上运行 {@code BAAI/bge-small-zh-v1.5}：
 * <ul>
 *   <li>零显存占用、零外部 API 费用、通过 {@code X-Trace-Id} 与 {@code logs/iooi-voice.log} 双向关联；</li>
 *   <li>当本地 Python 微服务暂未启动时温和返回 {@link Optional#empty()}，业务自动回落时间倒序召回，绝不影响主对话。</li>
 * </ul>
 */
public class HttpEmbeddingGateway implements EmbeddingGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpEmbeddingGateway.class);

    private final RestClient restClient;
    private final String baseUrl;
    private final int expectedDimension;

    public HttpEmbeddingGateway(EmbeddingProperties properties) {
        this.baseUrl = properties.baseUrl().replaceAll("/+$", "");
        this.expectedDimension = properties.dimension();
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(properties.timeoutSeconds()));
        this.restClient = RestClient.builder()
                .baseUrl(this.baseUrl)
                .requestFactory(factory)
                .build();
    }

    @Override
    public Optional<float[]> embedDocument(String text) {
        return requestEmbedding(text, "document");
    }

    @Override
    public Optional<float[]> embedQuery(String text) {
        return requestEmbedding(text, "query");
    }

    @Override
    public int dimension() {
        return expectedDimension;
    }

    @Override
    public String providerName() {
        return "http:" + baseUrl;
    }

    private Optional<float[]> requestEmbedding(String text, String mode) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String traceId = "emb-" + UUID.randomUUID().toString().substring(0, 8);
        long startNs = System.nanoTime();
        try {
            LocalEmbedResponse resp = restClient.post()
                    .uri("/embed")
                    .header("X-Trace-Id", traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("texts", List.of(text.trim()), "mode", mode))
                    .retrieve()
                    .body(LocalEmbedResponse.class);

            if (resp == null || resp.embeddings() == null || resp.embeddings().isEmpty()) {
                log.warn("[trace={}] Local /embed returned empty embeddings", traceId);
                return Optional.empty();
            }
            List<Double> raw = resp.embeddings().get(0);
            if (raw == null || raw.size() != expectedDimension) {
                log.warn("[trace={}] Local /embed dimension mismatch: expected={}, actual={}",
                        traceId, expectedDimension, raw == null ? 0 : raw.size());
                return Optional.empty();
            }
            float[] vec = new float[raw.size()];
            for (int i = 0; i < raw.size(); i++) {
                vec[i] = raw.get(i).floatValue();
            }
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.debug("[trace={}] Local /embed ok mode={} dim={} cost={}ms", traceId, mode, vec.length, costMs);
            return Optional.of(VectorLiteralCodec.l2Normalize(vec));
        } catch (Exception ex) {
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("[trace={}] Local /embed unavailable (service={}, cost={}ms): {}",
                    traceId, baseUrl, costMs, ex.getMessage());
            return Optional.empty();
        }
    }

    private record LocalEmbedResponse(
            List<List<Double>> embeddings,
            Integer dimension,
            String model
    ) {}
}

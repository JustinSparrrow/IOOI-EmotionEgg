package com.iooi.agent.embedding;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * 标准 OpenAI 兼容协议向量化网关（兼容硅基流动 / 阿里云百炼 / OpenAI {@code /v1/embeddings}）。
 *
 * <p>只需在 {@code .env} 中设置 {@code EMBEDDING_PROVIDER=openai-compatible}、
 * {@code EMBEDDING_BASE_URL}、{@code EMBEDDING_API_KEY}、{@code EMBEDDING_MODEL} 即可零改代码切换。
 */
public class OpenAiCompatibleEmbeddingGateway implements EmbeddingGateway {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleEmbeddingGateway.class);

    private final RestClient restClient;
    private final String baseUrl;
    private final String model;
    private final int expectedDimension;

    public OpenAiCompatibleEmbeddingGateway(EmbeddingProperties properties) {
        this.baseUrl = properties.baseUrl().replaceAll("/+$", "");
        this.model = properties.model();
        this.expectedDimension = properties.dimension();

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(properties.timeoutSeconds()));

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(this.baseUrl)
                .requestFactory(factory);
        if (properties.apiKey() != null && !properties.apiKey().isBlank()) {
            builder.defaultHeader("Authorization", "Bearer " + properties.apiKey().trim());
        }
        this.restClient = builder.build();
    }

    @Override
    public Optional<float[]> embedDocument(String text) {
        return callEmbeddingsEndpoint(text);
    }

    @Override
    public Optional<float[]> embedQuery(String text) {
        return callEmbeddingsEndpoint(text);
    }

    @Override
    public int dimension() {
        return expectedDimension;
    }

    @Override
    public String providerName() {
        return "openai-compatible:" + model;
    }

    private Optional<float[]> callEmbeddingsEndpoint(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String uri = baseUrl.endsWith("/v1") ? "/embeddings" : "/v1/embeddings";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", text.trim());
        body.put("dimensions", expectedDimension);

        try {
            OpenAiEmbeddingResponse resp = restClient.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(OpenAiEmbeddingResponse.class);

            if (resp == null || resp.data() == null || resp.data().isEmpty()) {
                return Optional.empty();
            }
            List<Double> raw = resp.data().get(0).embedding();
            if (raw == null || raw.size() != expectedDimension) {
                log.warn("OpenAI-compatible embedding dimension mismatch: expected={}, actual={}",
                        expectedDimension, raw == null ? 0 : raw.size());
                return Optional.empty();
            }
            float[] vec = new float[raw.size()];
            for (int i = 0; i < raw.size(); i++) {
                vec[i] = raw.get(i).floatValue();
            }
            return Optional.of(VectorLiteralCodec.l2Normalize(vec));
        } catch (Exception ex) {
            log.warn("OpenAI-compatible embedding failed (baseUrl={}, model={}): {}",
                    baseUrl, model, ex.getMessage());
            return Optional.empty();
        }
    }

    private record OpenAiEmbeddingResponse(List<EmbeddingDatum> data) {
        private record EmbeddingDatum(List<Double> embedding) {}
    }
}

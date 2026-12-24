package com.iooi.agent.embedding;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 文本向量化与长期记忆检索配置项（对应 {@code application.yml} 中的 {@code app.embedding.*}）。
 *
 * <p>默认通过 {@code provider=http} 复用本地 Python 语音微服务的 {@code POST /embed}（CPU 跑
 * {@code bge-small-zh-v1.5}，零显存零费用）；修改环境变量为 {@code openai-compatible} 并配置
 * {@code EMBEDDING_BASE_URL / EMBEDDING_API_KEY / EMBEDDING_MODEL} 即可零改代码切换外部向量服务。
 */
@ConfigurationProperties(prefix = "app.embedding")
public record EmbeddingProperties(
        String provider,
        String baseUrl,
        String apiKey,
        String model,
        int dimension,
        int timeoutSeconds,
        double similarityThreshold,
        double dedupThreshold,
        int recallTopK,
        boolean autoExtractEnabled
) {
    public EmbeddingProperties {
        if (provider == null || provider.isBlank()) {
            provider = "http";
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "http://127.0.0.1:18090";
        }
        if (apiKey == null) {
            apiKey = "";
        }
        if (model == null || model.isBlank()) {
            model = "bge-small-zh-v1.5";
        }
        if (dimension <= 0) {
            dimension = 512;
        }
        if (timeoutSeconds <= 0) {
            timeoutSeconds = 10;
        }
        if (similarityThreshold <= 0.0 || similarityThreshold >= 1.0) {
            similarityThreshold = 0.35;
        }
        if (dedupThreshold <= 0.0 || dedupThreshold > 1.0) {
            dedupThreshold = 0.86;
        }
        if (recallTopK <= 0) {
            recallTopK = 5;
        }
    }

    /**
     * 单元测试或默认场景快捷构造器（默认启用 Stub 或本地 512 维参数）。
     */
    public static EmbeddingProperties defaults(String provider) {
        return new EmbeddingProperties(
                provider,
                "http://127.0.0.1:18090",
                "",
                "bge-small-zh-v1.5",
                512,
                10,
                0.35,
                0.86,
                5,
                true
        );
    }
}

package com.iooi.agent.embedding;

import java.util.Locale;
import java.util.Optional;

/**
 * 离线确定性特征哈希向量网关（供单测与零依赖离线开发使用）。
 *
 * <p>通过中文单字与 2-gram 特征哈希（Feature Hashing）映射到指定维度的单位球面：
 * 相同/相近词汇在余弦空间内具有高相似度，确保离线测试也能真实校验 pgvector 语义召回与去重逻辑。
 */
public class StubEmbeddingGateway implements EmbeddingGateway {

    private final int dimension;

    public StubEmbeddingGateway(int dimension) {
        this.dimension = dimension > 0 ? dimension : 512;
    }

    @Override
    public Optional<float[]> embedDocument(String text) {
        return embedInternal(text);
    }

    @Override
    public Optional<float[]> embedQuery(String text) {
        return embedInternal(text);
    }

    @Override
    public int dimension() {
        return dimension;
    }

    @Override
    public String providerName() {
        return "stub-hash-" + dimension;
    }

    private Optional<float[]> embedInternal(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return Optional.empty();
        }
        String normalized = rawText.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）【】《》—…·]+", "");
        if (normalized.isEmpty()) {
            return Optional.empty();
        }

        float[] vec = new float[dimension];
        // 1. 单字符特征（权重 1.0）
        for (int i = 0; i < normalized.length(); i++) {
            int hash = fnv1a(normalized.substring(i, i + 1));
            int bucket = Math.floorMod(hash, dimension);
            float sign = (hash & 1) == 0 ? 1.0f : -1.0f;
            vec[bucket] += sign;
        }
        // 2. 相邻 2-gram 词组特征（权重 1.5，突出“答辩”“咖啡”“羽毛球”等双字词语义）
        for (int i = 0; i + 1 < normalized.length(); i++) {
            int hash = fnv1a("bi:" + normalized.substring(i, i + 2));
            int bucket = Math.floorMod(hash, dimension);
            float sign = (hash & 1) == 0 ? 1.5f : -1.5f;
            vec[bucket] += sign;
        }
        return Optional.of(VectorLiteralCodec.l2Normalize(vec));
    }

    private int fnv1a(String token) {
        int hash = 0x811c9dc5;
        for (int i = 0; i < token.length(); i++) {
            hash ^= token.charAt(i);
            hash *= 0x01000193;
        }
        return hash;
    }
}

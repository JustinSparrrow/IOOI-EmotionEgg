package com.iooi.agent.embedding;

import java.util.Locale;

/**
 * PostgreSQL {@code pgvector} 向量文本字面量编解码与余弦相似度工具类。
 *
 * <p>采用标准 {@code "[0.012345,-0.045678,...]"} 字面量配合 {@code CAST(:vec AS vector)}，
 * 避免引入额外 JDBC/Hibernate 方言插件，在 Spring Boot 4.2 / Hibernate 7 下零兼容风险且原生走 HNSW 索引。
 */
public final class VectorLiteralCodec {

    private VectorLiteralCodec() {
    }

    /**
     * 将浮点向量格式化为 PostgreSQL {@code vector} 合法字面量，并校验维度与数值有限性。
     */
    public static String toPgVectorLiteral(float[] vector, int expectedDimension) {
        if (vector == null || vector.length == 0) {
            throw new IllegalArgumentException("embedding vector must not be empty");
        }
        if (expectedDimension > 0 && vector.length != expectedDimension) {
            throw new IllegalArgumentException(
                    "embedding dimension mismatch: expected=" + expectedDimension + ", actual=" + vector.length
            );
        }
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            float v = vector[i];
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException("embedding contains non-finite float at index " + i);
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.ROOT, "%.6f", v));
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * 对任意向量执行 L2 单位长度归一化（若为零向量则原样返回）。
     */
    public static float[] l2Normalize(float[] vector) {
        if (vector == null || vector.length == 0) {
            return vector;
        }
        double sumSq = 0.0;
        for (float v : vector) {
            sumSq += (double) v * v;
        }
        if (sumSq <= 1e-12) {
            return vector;
        }
        float norm = (float) Math.sqrt(sumSq);
        float[] out = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            out[i] = vector[i] / norm;
        }
        return out;
    }

    /**
     * 计算两个等长向量的余弦相似度（范围 {@code [-1.0, 1.0]}）。
     */
    public static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA <= 1e-12 || normB <= 1e-12) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}

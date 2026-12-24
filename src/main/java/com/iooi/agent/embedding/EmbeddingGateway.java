package com.iooi.agent.embedding;

import java.util.Optional;

/**
 * 协议无关的文本向量化网关端口（Hexagonal / Port-Adapter 边界）。
 *
 * <p>长期记忆检索、写入与语义去重均只依赖本接口，具体实现可自由切换：
 * <ul>
 *   <li>{@link HttpEmbeddingGateway}：默认对接本地 Python 微服务 {@code POST /embed}（CPU 跑 bge-small-zh-v1.5，零显存零费用）；</li>
 *   <li>{@link OpenAiCompatibleEmbeddingGateway}：对接硅基流动 / 阿里云百炼 / OpenAI 标准 {@code /v1/embeddings}；</li>
 *   <li>{@link StubEmbeddingGateway}：离线确定性特征哈希向量，用于单测或无向量服务场景。</li>
 * </ul>
 */
public interface EmbeddingGateway {

    /**
     * 将待入库的长期记忆文本编码为归一化向量（BGE 文档模式）。
     *
     * <p>网络不可达或服务未启动时返回 {@link Optional#empty()}，允许业务层优雅降级而不阻塞主对话。
     */
    Optional<float[]> embedDocument(String text);

    /**
     * 将用户当前提问或检索关键词编码为归一化向量（BGE 查询模式，可自动附带检索指令前缀）。
     */
    Optional<float[]> embedQuery(String text);

    /**
     * 当前配置的向量维度（默认 512，需与 Flyway V4 {@code vector(512)} 保持一致）。
     */
    int dimension();

    /**
     * 当前启用的向量提供方标识（用于日志与健康检查可观测性）。
     */
    String providerName();
}

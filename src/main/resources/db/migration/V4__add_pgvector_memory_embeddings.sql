-- =====================================================================
-- V4: 阶段 4 长期记忆向量化（pgvector 扩展 + 512 维向量列 + HNSW 余弦索引）
-- 设计说明：
--   1. 默认维度 512 匹配本地轻量中文向量模型 BAAI/bge-small-zh-v1.5（CPU ~10ms、0 显存）；
--   2. 使用 HNSW（Hierarchical Navigable Small World）+ vector_cosine_ops，
--      无需像 IVFFlat 那样等待海量数据后再建聚类中心，从小样本到大样本均可稳定召回；
--   3. embedding 允许为 NULL，确保在离线/未启动向量服务时仍可平滑降级为时间倒序兜底。
-- =====================================================================

CREATE EXTENSION IF NOT EXISTS vector;

ALTER TABLE agent_memories
    ADD COLUMN IF NOT EXISTS embedding vector(512) NULL;

CREATE INDEX IF NOT EXISTS idx_agent_memories_embedding_hnsw
    ON agent_memories USING hnsw (embedding vector_cosine_ops);

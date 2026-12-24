package com.iooi.agent.repository;

import com.iooi.agent.entity.AgentMemoryEntity;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 长期记忆（情景记忆 + 偏好记忆）仓储，内置 PostgreSQL {@code pgvector} 余弦相似度语义检索。
 */
public interface AgentMemoryRepository extends JpaRepository<AgentMemoryEntity, Long> {

    /**
     * 向量检索结果轻量投影（避免原生 SQL 中 TIMESTAMPTZ 与驱动类型映射差异）。
     */
    interface MemorySimilarityRow {
        Long getId();

        String getMemoryType();

        String getContent();

        Double getSimilarity();
    }

    /**
     * 查询某用户当前未过期的有效记忆（偏好记忆 {@code expiresAt IS NULL} 或未到期的情景记忆）。
     */
    @Query("""
            SELECT m FROM AgentMemoryEntity m
            WHERE m.userId = :userId
              AND (m.expiresAt IS NULL OR m.expiresAt > :now)
            ORDER BY m.id DESC
            """)
    List<AgentMemoryEntity> findActiveByUserId(
            @Param("userId") Long userId,
            @Param("now") OffsetDateTime now,
            Pageable pageable
    );

    Optional<AgentMemoryEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * 更新单条记忆的 {@code pgvector} 512 维向量列（自动纳入 HNSW 余弦索引）。
     */
    @Modifying
    @Query(
            value = "UPDATE agent_memories SET embedding = CAST(:embedding AS vector) WHERE id = :id",
            nativeQuery = true
    )
    int updateEmbedding(@Param("id") Long id, @Param("embedding") String vectorLiteral);

    /**
     * 基于 {@code pgvector} 余弦距离运算符（{@code <=>}）按当前话题语义召回某用户的未过期记忆 Top-K。
     *
     * <p>强绑定 {@code user_id = :userId} 杜绝跨用户召回；相似度 {@code 1 - (embedding <=> query)} 越接近 1 越相关。
     */
    @Query(
            value = """
                    SELECT id AS id,
                           memory_type AS memoryType,
                           content AS content,
                           (1.0 - (embedding <=> CAST(:queryVector AS vector))) AS similarity
                    FROM agent_memories
                    WHERE user_id = :userId
                      AND (expires_at IS NULL OR expires_at > :now)
                      AND embedding IS NOT NULL
                    ORDER BY embedding <=> CAST(:queryVector AS vector) ASC
                    LIMIT :limit
                    """,
            nativeQuery = true
    )
    List<MemorySimilarityRow> searchSimilarActiveMemories(
            @Param("userId") Long userId,
            @Param("now") OffsetDateTime now,
            @Param("queryVector") String queryVector,
            @Param("limit") int limit
    );

    /**
     * 查找当前用户尚未生成向量的历史有效记忆（供增量回填 / 重建向量索引使用）。
     */
    @Query(
            value = """
                    SELECT * FROM agent_memories
                    WHERE user_id = :userId
                      AND (expires_at IS NULL OR expires_at > :now)
                      AND embedding IS NULL
                    ORDER BY id DESC
                    LIMIT :limit
                    """,
            nativeQuery = true
    )
    List<AgentMemoryEntity> findActiveWithoutEmbedding(
            @Param("userId") Long userId,
            @Param("now") OffsetDateTime now,
            @Param("limit") int limit
    );

    /**
     * 统计某用户已具备向量的有效记忆数量（用于前端面板可观测性展示）。
     */
    @Query(
            value = """
                    SELECT COUNT(*) FROM agent_memories
                    WHERE user_id = :userId
                      AND (expires_at IS NULL OR expires_at > :now)
                      AND embedding IS NOT NULL
                    """,
            nativeQuery = true
    )
    long countEmbeddedActiveByUserId(@Param("userId") Long userId, @Param("now") OffsetDateTime now);

    /**
     * 定时清理已过期的情景记忆，保持 pgvector HNSW 索引轻量紧凑。
     */
    @Modifying
    @Query("DELETE FROM AgentMemoryEntity m WHERE m.expiresAt IS NOT NULL AND m.expiresAt <= :now")
    int deleteExpiredMemories(@Param("now") OffsetDateTime now);
}

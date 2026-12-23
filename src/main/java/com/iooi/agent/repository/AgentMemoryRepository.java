package com.iooi.agent.repository;

import com.iooi.agent.entity.AgentMemoryEntity;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 长期记忆（情景记忆 + 偏好记忆）仓储。
 */
public interface AgentMemoryRepository extends JpaRepository<AgentMemoryEntity, Long> {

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
}

package com.iooi.agent.repository;

import com.iooi.agent.entity.AgentRunEntity;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 单次对话运行结果与审计仓储。
 */
public interface AgentRunRepository extends JpaRepository<AgentRunEntity, Long> {

    /**
     * 按情绪事件主键查询已有运行记录（用于同 event_id 断网重传时直接幂等返回结果，不重复花钱调 LLM）。
     */
    Optional<AgentRunEntity> findByInteractionId(Long interactionId);

    /**
     * 强绑定 userId 查询运行审计记录，防跨用户越权查看。
     */
    Optional<AgentRunEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * 统计某用户在东八区当日已执行的对话轮次，用于应用层防刷日限额检查。
     */
    long countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(
            Long userId,
            OffsetDateTime startInclusive,
            OffsetDateTime endExclusive
    );
}

package com.iooi.agent.repository;

import com.iooi.agent.entity.AgentToolCallEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 工具调用隐私审计日志仓储。
 */
public interface AgentToolCallRepository extends JpaRepository<AgentToolCallEntity, Long> {

    List<AgentToolCallEntity> findByRunIdOrderByIdAsc(Long runId);
}

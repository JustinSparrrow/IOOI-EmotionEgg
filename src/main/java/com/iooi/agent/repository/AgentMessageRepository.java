package com.iooi.agent.repository;

import com.iooi.agent.entity.AgentMessageEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 会话短期对话历史仓储。
 */
public interface AgentMessageRepository extends JpaRepository<AgentMessageEntity, Long> {

    /**
     * 按时间倒序取最近 6 条消息（即最近 3 轮 user/assistant 对话），命中 {@code idx_agent_messages_session_created}。
     */
    List<AgentMessageEntity> findTop6BySessionIdOrderByCreatedAtDescIdDesc(Long sessionId);
}

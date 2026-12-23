package com.iooi.agent.repository;

import com.iooi.agent.entity.AgentSessionEntity;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 设备对话会话与租约仓储。
 */
public interface AgentSessionRepository extends JpaRepository<AgentSessionEntity, Long> {

    Optional<AgentSessionEntity> findByUserIdAndDeviceIdAndSessionKey(
            Long userId,
            Long deviceId,
            String sessionKey
    );
}

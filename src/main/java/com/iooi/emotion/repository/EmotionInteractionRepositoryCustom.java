package com.iooi.emotion.repository;

import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * 情绪交互表自定义仓储扩展：提供 PostgreSQL 原生原子幂等写入能力。
 */
public interface EmotionInteractionRepositoryCustom {

    /**
     * 执行 {@code INSERT ... ON CONFLICT (device_id, event_id) DO NOTHING RETURNING id}。
     *
     * <p>相比捕获唯一键异常，PostgreSQL {@code ON CONFLICT DO NOTHING} 不会导致当前事务进入
     * aborted 状态（错误码 25P02），可在同一事务内安全查回已存在记录进行幂等/冲突判定。
     *
     * @return 若首次写入成功则返回新生成的主键 ID；若命中唯一键冲突则返回 {@link Optional#empty()}
     */
    Optional<Long> insertIgnoreConflict(
            Long userId,
            Long deviceId,
            String eventId,
            OffsetDateTime occurredAt,
            OffsetDateTime receivedAt,
            String text,
            String emotionLabel,
            String suggestion,
            String audioPath,
            String videoPath,
            String networkState,
            String agentSessionKey
    );
}

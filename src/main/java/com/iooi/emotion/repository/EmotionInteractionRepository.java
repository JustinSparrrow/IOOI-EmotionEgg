package com.iooi.emotion.repository;

import com.iooi.emotion.entity.EmotionInteractionEntity;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 情绪交互事件数据访问层（结合 JPA 派生查询与自定义 PostgreSQL 原子幂等写入）。
 */
public interface EmotionInteractionRepository
        extends JpaRepository<EmotionInteractionEntity, Long>, EmotionInteractionRepositoryCustom {

    /**
     * 按主键与所属用户联合查询单条情绪记录（用于记忆关联事件时防跨用户越权引用）。
     */
    Optional<EmotionInteractionEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * 按唯一键 {@code (device_id, event_id)} 查回已有事件，用于幂等重复返回或 409 冲突比对。
     */
    Optional<EmotionInteractionEntity> findByDeviceIdAndEventId(Long deviceId, String eventId);

    /**
     * 分页查询用户全量情绪交互（按 {@code occurred_at DESC, id DESC} 命中复合索引 {@code idx_emotion_user_occurred}）。
     */
    Page<EmotionInteractionEntity> findByUserIdOrderByOccurredAtDescIdDesc(Long userId, Pageable pageable);

    /**
     * 分页查询用户在指定左闭右开时间区间 {@code [start, end)} 内的情绪交互。
     */
    Page<EmotionInteractionEntity> findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtDescIdDesc(
            Long userId,
            OffsetDateTime startInclusive,
            OffsetDateTime endExclusive,
            Pageable pageable
    );

    /**
     * 获取用户最近一条情绪交互（等价于分页第 1 条）。
     */
    Optional<EmotionInteractionEntity> findFirstByUserIdOrderByOccurredAtDescIdDesc(Long userId);

    /**
     * 查询用户存在情绪记录的所有年份（按东八区 {@code Asia/Shanghai} 转换后倒序去重）。
     */
    @Query(value = """
            SELECT DISTINCT EXTRACT(YEAR FROM occurred_at AT TIME ZONE 'Asia/Shanghai')::INT AS y
            FROM emotion_interactions
            WHERE user_id = :userId
            ORDER BY y DESC
            """, nativeQuery = true)
    List<Integer> findDistinctYearsByUserId(@Param("userId") Long userId);

    /**
     * 轻量投影查询指定时间窗口内用于众数统计的最小字段集（只取 id、occurredAt、emotionLabel，避免回表拉取大文本）。
     */
    List<TrendProjection> findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtAscIdAsc(
            Long userId,
            OffsetDateTime startInclusive,
            OffsetDateTime endExclusive
    );

    /**
     * 趋势统计轻量投影接口。
     */
    interface TrendProjection {
        Long getId();
        OffsetDateTime getOccurredAt();
        String getEmotionLabel();
    }
}

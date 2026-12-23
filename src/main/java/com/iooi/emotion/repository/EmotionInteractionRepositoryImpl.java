package com.iooi.emotion.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link EmotionInteractionRepositoryCustom} 的 PostgreSQL JDBC 实现。
 */
@Repository
public class EmotionInteractionRepositoryImpl implements EmotionInteractionRepositoryCustom {

    private static final String INSERT_ON_CONFLICT_SQL = """
            INSERT INTO emotion_interactions (
                user_id, device_id, event_id, occurred_at, received_at,
                text, emotion_label, suggestion, audio_path, video_path,
                network_state, agent_session_key, agent_reply
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '')
            ON CONFLICT (device_id, event_id) DO NOTHING
            RETURNING id
            """;

    private final JdbcTemplate jdbcTemplate;

    public EmotionInteractionRepositoryImpl(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<Long> insertIgnoreConflict(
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
    ) {
        List<Long> ids = jdbcTemplate.query(
                INSERT_ON_CONFLICT_SQL,
                (rs, rowNum) -> rs.getLong("id"),
                userId,
                deviceId,
                eventId,
                occurredAt,
                receivedAt,
                text,
                emotionLabel,
                suggestion,
                audioPath,
                videoPath,
                networkState,
                agentSessionKey
        );
        return ids.stream().findFirst();
    }
}

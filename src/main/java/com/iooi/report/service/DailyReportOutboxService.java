package com.iooi.report.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 合并型 Outbox 日报写入器：与情绪事件落库共享同一数据库事务。
 *
 * <p>工程要点：使用 PostgreSQL 原生 {@code INSERT ... ON CONFLICT (user_id, report_date) DO UPDATE}，
 * 将同一用户同一天内的多次上报自动合并为同一行记录并递增 {@code version}，确保即使 Redis 宕机也绝不丢失日报聚合任务。
 */
@Service
public class DailyReportOutboxService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final String UPSERT_DIRTY_SQL = """
            INSERT INTO daily_reports (
                user_id, report_date, status, version, completed_version,
                available_at, created_at, updated_at
            )
            VALUES (?, ?, 'pending', 1, 0, ?, ?, ?)
            ON CONFLICT (user_id, report_date)
            DO UPDATE SET
                version = daily_reports.version + 1,
                status = 'pending',
                available_at = EXCLUDED.available_at,
                updated_at = EXCLUDED.updated_at
            """;

    private final JdbcTemplate jdbcTemplate;

    public DailyReportOutboxService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 在当前业务事务中将指定事件归属东八区日期的日报标记为待重算（递增版本号）。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void markReportDirty(Long userId, OffsetDateTime occurredAt) {
        LocalDate reportDate = occurredAt.atZoneSameInstant(SHANGHAI).toLocalDate();
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        jdbcTemplate.update(UPSERT_DIRTY_SQL, userId, reportDate, now, now, now);
    }
}

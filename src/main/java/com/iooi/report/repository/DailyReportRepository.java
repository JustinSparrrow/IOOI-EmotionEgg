package com.iooi.report.repository;

import com.iooi.report.entity.DailyReportEntity;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 每日情绪日报与 Outbox 任务仓储。
 */
public interface DailyReportRepository extends JpaRepository<DailyReportEntity, Long> {

    /**
     * 按唯一键 {@code (user_id, report_date)} 查询某用户指定日期的情绪日报。
     */
    Optional<DailyReportEntity> findByUserIdAndReportDate(Long userId, LocalDate reportDate);

    /**
     * 扫描到期且待处理的 Outbox 日报任务（精准命中 PostgreSQL 部分索引 {@code idx_daily_reports_outbox_scan}）。
     */
    List<DailyReportEntity> findTop20ByStatusInAndAvailableAtLessThanEqualOrderByAvailableAtAsc(
            List<String> statuses,
            OffsetDateTime now
    );
}

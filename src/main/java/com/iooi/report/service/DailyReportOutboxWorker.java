package com.iooi.report.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Outbox 每日情绪日报后台扫表追平 Worker（阶段 4 接入 Redis 实时唤醒后，本扫表器仍作为宕机兜底防丢机制）。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.scheduler-enabled", havingValue = "true", matchIfMissing = true)
public class DailyReportOutboxWorker {

    private final DailyReportService reportService;

    public DailyReportOutboxWorker(DailyReportService reportService) {
        this.reportService = reportService;
    }

    /**
     * 定期扫描到期的 {@code pending / failed} 日报任务并聚合写回（默认每 5 秒轮询一次）。
     */
    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:5000}")
    public void pollOutbox() {
        reportService.processDueReports();
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "app.outbox.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingConfig {
    }
}

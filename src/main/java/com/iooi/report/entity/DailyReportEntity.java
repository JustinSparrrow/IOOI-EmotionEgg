package com.iooi.report.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * 每日情绪日报与合并型异步 Outbox 任务实体（映射 {@code daily_reports} 表）。
 *
 * <p>核心工程亮点——「合并型 Outbox 状态机」：
 * <ul>
 *   <li>唯一键 {@code (user_id, report_date)} 保证同一用户同一天只存在一行任务记录；</li>
 *   <li>当天每新增一条情绪事件，只需同事务调用 {@link #markDirty(OffsetDateTime)} 递增 {@code version}，
 *       将高频写合并为一次异步聚合，避免队列风暴；</li>
 *   <li>后台 Worker 完成某版本 {@code processedVersion} 的计算并调用 {@link #applyCompletedVersion} 时：
 *       若期间没有新事件（{@code version == processedVersion}）则流转为 {@code ready}；
 *       若期间又涌入新事件（{@code version > processedVersion}），则保存当前计数但保持 {@code pending} 等待追平！</li>
 * </ul>
 */
@Entity
@Table(name = "daily_reports")
public class DailyReportEntity {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_READY = "ready";
    public static final String STATUS_FAILED = "failed";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "report_date", nullable = false)
    private LocalDate reportDate;

    @Column(name = "status", nullable = false, length = 16)
    private String status = STATUS_PENDING;

    @Column(name = "version", nullable = false)
    private long version = 1L;

    @Column(name = "completed_version", nullable = false)
    private long completedVersion = 0L;

    @Column(name = "happy_count", nullable = false)
    private int happyCount = 0;

    @Column(name = "sad_count", nullable = false)
    private int sadCount = 0;

    @Column(name = "angry_count", nullable = false)
    private int angryCount = 0;

    @Column(name = "neutral_count", nullable = false)
    private int neutralCount = 0;

    @Column(name = "fear_count", nullable = false)
    private int fearCount = 0;

    @Column(name = "disgust_count", nullable = false)
    private int disgustCount = 0;

    @Column(name = "surprise_count", nullable = false)
    private int surpriseCount = 0;

    @Column(name = "summary", nullable = false, columnDefinition = "TEXT")
    private String summary = "";

    @Column(name = "retry_count", nullable = false)
    private int retryCount = 0;

    @Column(name = "last_error", nullable = false, length = 255)
    private String lastError = "";

    @Column(name = "available_at", nullable = false)
    private OffsetDateTime availableAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected DailyReportEntity() {
    }

    public DailyReportEntity(Long userId, LocalDate reportDate, OffsetDateTime now) {
        this.userId = userId;
        this.reportDate = reportDate;
        this.status = STATUS_PENDING;
        this.version = 1L;
        this.completedVersion = 0L;
        this.availableAt = now;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /**
     * 7 类情绪计数快照值对象。
     */
    public record EmotionCounts(
            int happy,
            int sad,
            int angry,
            int neutral,
            int fear,
            int disgust,
            int surprise
    ) {}

    /**
     * 当天有新情绪事件落库时标记日报需要重新聚合（合并同一天多次写入，递增目标版本号）。
     */
    public void markDirty(OffsetDateTime now) {
        this.version += 1;
        this.status = STATUS_PENDING;
        this.availableAt = now;
        this.updatedAt = now;
    }

    /**
     * 回写某一版本 {@code processedVersion} 的聚合结果。
     *
     * <p>防止乱序覆盖：若回写的版本号落后于已完成的 {@code completedVersion} 则直接忽略；
     * 若回写期间又有新事件到来（{@code this.version > processedVersion}），则保持 {@code pending} 触发追平。
     */
    public void applyCompletedVersion(
            long processedVersion,
            EmotionCounts counts,
            String summary,
            OffsetDateTime now
    ) {
        if (processedVersion < this.completedVersion) {
            return;
        }
        this.happyCount = counts.happy();
        this.sadCount = counts.sad();
        this.angryCount = counts.angry();
        this.neutralCount = counts.neutral();
        this.fearCount = counts.fear();
        this.disgustCount = counts.disgust();
        this.surpriseCount = counts.surprise();
        this.summary = summary == null ? "" : summary;
        this.completedVersion = processedVersion;
        this.retryCount = 0;
        this.lastError = "";
        this.status = (this.completedVersion >= this.version) ? STATUS_READY : STATUS_PENDING;
        this.updatedAt = now;
    }

    /**
     * 标记本轮异步生成失败，并设置退避后的下次可重试时间 {@code nextAvailableAt}。
     */
    public void markFailed(String errorMessage, OffsetDateTime nextAvailableAt, OffsetDateTime now) {
        this.status = STATUS_FAILED;
        this.retryCount += 1;
        this.lastError = truncateError(errorMessage);
        this.availableAt = nextAvailableAt;
        this.updatedAt = now;
    }

    /**
     * 用户主动触发失败日报重放（对应 {@code POST /api/reports/{date}/retry}）：立即置回待执行状态。
     */
    public void scheduleManualRetry(OffsetDateTime now) {
        this.status = STATUS_PENDING;
        this.availableAt = now;
        this.lastError = "";
        this.updatedAt = now;
    }

    private String truncateError(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        return trimmed.length() <= 255 ? trimmed : trimmed.substring(0, 255);
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public LocalDate getReportDate() {
        return reportDate;
    }

    public String getStatus() {
        return status;
    }

    public long getVersion() {
        return version;
    }

    public long getCompletedVersion() {
        return completedVersion;
    }

    public int getHappyCount() {
        return happyCount;
    }

    public int getSadCount() {
        return sadCount;
    }

    public int getAngryCount() {
        return angryCount;
    }

    public int getNeutralCount() {
        return neutralCount;
    }

    public int getFearCount() {
        return fearCount;
    }

    public int getDisgustCount() {
        return disgustCount;
    }

    public int getSurpriseCount() {
        return surpriseCount;
    }

    public String getSummary() {
        return summary;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public String getLastError() {
        return lastError;
    }

    public OffsetDateTime getAvailableAt() {
        return availableAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}

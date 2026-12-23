package com.iooi.report.service;

import com.iooi.common.web.ApiException;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.emotion.repository.EmotionInteractionRepository.TrendProjection;
import com.iooi.report.dto.DailyReportResponse;
import com.iooi.report.entity.DailyReportEntity;
import com.iooi.report.entity.DailyReportEntity.EmotionCounts;
import com.iooi.report.repository.DailyReportRepository;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 每日情绪日报查询、手动重试与 Outbox 后台追平聚合服务。
 */
@Service
public class DailyReportService {

    private static final Logger log = LoggerFactory.getLogger(DailyReportService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final List<String> SCANNABLE_STATUSES = List.of(
            DailyReportEntity.STATUS_PENDING,
            DailyReportEntity.STATUS_FAILED
    );

    private final DailyReportRepository reportRepository;
    private final EmotionInteractionRepository emotionRepository;

    public DailyReportService(
            DailyReportRepository reportRepository,
            EmotionInteractionRepository emotionRepository
    ) {
        this.reportRepository = reportRepository;
        this.emotionRepository = emotionRepository;
    }

    /**
     * 查询当前用户指定日期（{@code YYYY-MM-DD}）的情绪日报状态与 7 类情绪计数。
     */
    @Transactional(readOnly = true)
    public DailyReportResponse getReport(Long userId, String rawDate) {
        LocalDate reportDate = parseIsoDate(rawDate);
        DailyReportEntity report = reportRepository.findByUserIdAndReportDate(userId, reportDate)
                .orElseThrow(() -> ApiException.notFound("该日期暂无情绪日报"));
        return DailyReportResponse.from(report);
    }

    /**
     * 手动触发指定日期日报重新入队（对应 {@code POST /api/reports/{date}/retry}）。
     */
    @Transactional
    public void scheduleRetry(Long userId, String rawDate) {
        LocalDate reportDate = parseIsoDate(rawDate);
        DailyReportEntity report = reportRepository.findByUserIdAndReportDate(userId, reportDate)
                .orElseThrow(() -> ApiException.notFound("该日期暂无情绪日报"));
        report.scheduleManualRetry(OffsetDateTime.now(SHANGHAI));
        reportRepository.save(report);
    }

    /**
     * 扫描并处理到期的一批 Outbox 待聚合日报（由定时 Worker 周期调用，Redis 宕机后也可兜底追平）。
     *
     * @return 本批成功处理的任务数量
     */
    public int processDueReports() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        List<DailyReportEntity> due = reportRepository
                .findTop20ByStatusInAndAvailableAtLessThanEqualOrderByAvailableAtAsc(SCANNABLE_STATUSES, now);
        int processed = 0;
        for (DailyReportEntity candidate : due) {
            if (processSingleReport(candidate.getId())) {
                processed++;
            }
        }
        return processed;
    }

    /**
     * 聚合单条 Outbox 日报记录：按东八区当日时间窗口统计 7 类情绪并凭版本号安全写回。
     */
    @Transactional
    public boolean processSingleReport(Long reportId) {
        DailyReportEntity report = reportRepository.findById(reportId).orElse(null);
        if (report == null) {
            return false;
        }
        if (DailyReportEntity.STATUS_READY.equals(report.getStatus())
                && report.getCompletedVersion() >= report.getVersion()) {
            return false;
        }

        long targetVersion = report.getVersion();
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        try {
            OffsetDateTime start = report.getReportDate().atStartOfDay(SHANGHAI).toOffsetDateTime();
            OffsetDateTime end = report.getReportDate().plusDays(1).atStartOfDay(SHANGHAI).toOffsetDateTime();

            List<TrendProjection> rows = emotionRepository
                    .findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtAscIdAsc(
                            report.getUserId(), start, end);

            EmotionCounts counts = countEmotions(rows);
            String summary = buildDailySummary(report.getReportDate(), rows.size(), counts);
            report.applyCompletedVersion(targetVersion, counts, summary, now);
            reportRepository.save(report);
            return true;
        } catch (Exception ex) {
            // 指数退避（30s -> 60s -> 120s ... 封顶 30 分钟），避免异常任务打满数据库
            long backoffSeconds = Math.min(1800L, 30L * (1L << Math.min(6, report.getRetryCount())));
            log.warn("Daily report aggregation failed (reportId={}, retry={}): {}",
                    reportId, report.getRetryCount() + 1, ex.getMessage());
            report.markFailed(ex.getMessage(), now.plusSeconds(backoffSeconds), now);
            reportRepository.save(report);
            return false;
        }
    }

    private EmotionCounts countEmotions(List<TrendProjection> rows) {
        int happy = 0, sad = 0, angry = 0, neutral = 0, fear = 0, disgust = 0, surprise = 0;
        for (TrendProjection row : rows) {
            if (row.getEmotionLabel() == null) {
                continue;
            }
            switch (row.getEmotionLabel()) {
                case "happy" -> happy++;
                case "sad" -> sad++;
                case "angry" -> angry++;
                case "neutral" -> neutral++;
                case "fear" -> fear++;
                case "disgust" -> disgust++;
                case "surprise" -> surprise++;
                default -> neutral++;
            }
        }
        return new EmotionCounts(happy, sad, angry, neutral, fear, disgust, surprise);
    }

    private String buildDailySummary(LocalDate date, int total, EmotionCounts counts) {
        if (total == 0) {
            return date + " 当日暂无情绪交互记录。";
        }
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("开心", counts.happy());
        map.put("低落", counts.sad());
        map.put("生气", counts.angry());
        map.put("平静", counts.neutral());
        map.put("焦虑", counts.fear());
        map.put("不适", counts.disgust());
        map.put("惊讶", counts.surprise());

        String dominant = map.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("平静");

        return String.format("%s 共记录 %d 次情绪互动，整体以「%s」为主，继续照顾好自己的感受呀～", date, total, dominant);
    }

    private LocalDate parseIsoDate(String rawDate) {
        if (rawDate == null || rawDate.isBlank()) {
            throw ApiException.badRequest("date 参数不能为空，格式须为 YYYY-MM-DD");
        }
        try {
            return LocalDate.parse(rawDate.trim());
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("date 参数格式须为 YYYY-MM-DD");
        }
    }
}

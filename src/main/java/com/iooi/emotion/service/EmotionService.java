package com.iooi.emotion.service;

import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.DominantEmotionResponse;
import com.iooi.emotion.dto.EmotionItemResponse;
import com.iooi.emotion.dto.EmotionPageResponse;
import com.iooi.emotion.dto.EmotionUploadRequest;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.entity.EmotionInteractionEntity;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.report.service.DailyReportOutboxService;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 情绪交互事件核心业务服务：负责并发安全幂等上报、按日/全量分页查询、有记录年份与趋势众数聚合。
 */
@Service
public class EmotionService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MIN_PAGE = 1;
    private static final int MAX_PAGE = 1_000_000;
    private static final int MIN_PAGE_SIZE = 1;
    private static final int MAX_PAGE_SIZE = 100;

    private final EmotionInteractionRepository repository;
    private final DailyReportOutboxService dailyReportOutboxService;

    public EmotionService(
            EmotionInteractionRepository repository,
            DailyReportOutboxService dailyReportOutboxService
    ) {
        this.repository = repository;
        this.dailyReportOutboxService = dailyReportOutboxService;
    }

    /**
     * 设备端上报情绪事件（默认不绑定 Agent 会话）。
     */
    @Transactional
    public EmotionUploadResponse upload(Long userId, Long deviceId, EmotionUploadRequest req) {
        return uploadInternal(userId, deviceId, req, "");
    }

    /**
     * 内部通用幂等落库逻辑（阶段 2 对话入口 {@code POST /api/agent/turns} 也可复用此“先落库事件”语义）。
     *
     * <p>幂等与冲突三态：
     * <ol>
     *   <li>首次上报 → 原子写入成功 → 返回 {@code (id, duplicate=false)}；</li>
     *   <li>断网重传（同 {@code device_id + event_id} 且核心字段一致）→ 返回原 {@code (id, duplicate=true)}；</li>
     *   <li>篡改重传（同 {@code device_id + event_id} 但内容不一致）→ 抛出 {@code 409 Conflict}。</li>
     * </ol>
     */
    @Transactional
    public EmotionUploadResponse uploadInternal(
            Long userId,
            Long deviceId,
            EmotionUploadRequest req,
            String agentSessionKey
    ) {
        String eventId = req.eventId().trim();
        String text = req.text().trim();
        if (eventId.isEmpty() || text.isEmpty()) {
            throw ApiException.badRequest("event_id 和 text 不能为空");
        }
        String normalizedEmotion = EmotionLabelNormalizer.normalize(req.emotionLabel());
        String suggestion = clean(req.suggestion());
        String audioPath = clean(req.audioPath());
        String videoPath = clean(req.videoPath());
        String networkState = clean(req.networkState());
        String sessionKey = clean(agentSessionKey);
        OffsetDateTime receivedAt = OffsetDateTime.now(SHANGHAI);

        // 1. 原子执行 PostgreSQL INSERT ... ON CONFLICT (device_id, event_id) DO NOTHING RETURNING id
        Optional<Long> insertedId = repository.insertIgnoreConflict(
                userId,
                deviceId,
                eventId,
                req.occurredAt(),
                receivedAt,
                text,
                normalizedEmotion,
                suggestion,
                audioPath,
                videoPath,
                networkState,
                sessionKey
        );
        if (insertedId.isPresent()) {
            // 事件与合并型 Outbox 日报任务同事务落库：Redis 即使挂掉也绝不丢失日报聚合任务
            dailyReportOutboxService.markReportDirty(userId, req.occurredAt());
            return new EmotionUploadResponse(insertedId.get(), false);
        }

        // 2. 命中唯一键冲突：查回已落库记录并严格校验载荷一致性
        EmotionInteractionEntity existing = repository.findByDeviceIdAndEventId(deviceId, eventId)
                .orElseThrow(() -> new IllegalStateException(
                        "Conflict detected on (device_id, event_id) but existing row not found"));

        if (!existing.matchesPayload(
                req.occurredAt(), text, normalizedEmotion, suggestion,
                audioPath, videoPath, networkState, sessionKey)) {
            throw ApiException.conflict("事件编号已用于不同内容");
        }
        return new EmotionUploadResponse(existing.getId(), true);
    }

    /**
     * 分页查询当前用户的历史情绪明细（可选按东八区日期 {@code YYYY-MM-DD} 过滤）。
     */
    @Transactional(readOnly = true)
    public EmotionPageResponse listEmotions(Long userId, String dateStr, int page, int pageSize) {
        if (page < MIN_PAGE || page > MAX_PAGE) {
            throw ApiException.badRequest("page 参数须在 1 到 1000000 之间");
        }
        if (pageSize < MIN_PAGE_SIZE || pageSize > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("page_size 参数须在 1 到 100 之间");
        }

        Pageable pageable = PageRequest.of(page - 1, pageSize);
        Page<EmotionInteractionEntity> resultPage;
        if (dateStr != null && !dateStr.isBlank()) {
            LocalDate date = parseIsoDate(dateStr);
            OffsetDateTime start = date.atStartOfDay(SHANGHAI).toOffsetDateTime();
            OffsetDateTime end = date.plusDays(1).atStartOfDay(SHANGHAI).toOffsetDateTime();
            resultPage = repository.findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtDescIdDesc(
                    userId, start, end, pageable
            );
        } else {
            resultPage = repository.findByUserIdOrderByOccurredAtDescIdDesc(userId, pageable);
        }

        List<EmotionItemResponse> items = resultPage.getContent().stream()
                .map(EmotionItemResponse::from)
                .toList();
        return new EmotionPageResponse(items, page, pageSize, resultPage.getTotalElements());
    }

    /**
     * 获取当前用户最近一条情绪交互；若尚无任何记录则返回 404 Not Found。
     */
    @Transactional(readOnly = true)
    public EmotionItemResponse getLastInteraction(Long userId) {
        EmotionInteractionEntity latest = repository.findFirstByUserIdOrderByOccurredAtDescIdDesc(userId)
                .orElseThrow(() -> ApiException.notFound("暂无情绪交互记录"));
        return EmotionItemResponse.from(latest);
    }

    /**
     * 获取当前用户存在情绪记录的年份列表（按东八区倒序）。
     */
    @Transactional(readOnly = true)
    public List<Integer> getEmotionYears(Long userId) {
        return repository.findDistinctYearsByUserId(userId);
    }

    /**
     * 按年 / 月 / 周 / 日四个维度统计当前用户的分桶情绪众数趋势。
     */
    @Transactional(readOnly = true)
    public DominantEmotionResponse getDominantEmotions(
            Long userId,
            String filter,
            Integer year,
            Integer month,
            Integer week,
            Integer day
    ) {
        EmotionTrendAggregator.QueryWindow window =
                EmotionTrendAggregator.resolveWindow(filter, year, month, week, day);

        List<EmotionTrendAggregator.EventPoint> points = repository
                .findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtAscIdAsc(
                        userId, window.startInclusive(), window.endExclusive())
                .stream()
                .map(row -> new EmotionTrendAggregator.EventPoint(
                        row.getId(), row.getOccurredAt(), row.getEmotionLabel()))
                .toList();

        return EmotionTrendAggregator.aggregate(window.filterType(), points);
    }

    private LocalDate parseIsoDate(String rawDate) {
        try {
            return LocalDate.parse(rawDate.trim());
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("date 参数格式须为 YYYY-MM-DD");
        }
    }

    private String clean(String value) {
        return value == null ? "" : value.trim();
    }
}

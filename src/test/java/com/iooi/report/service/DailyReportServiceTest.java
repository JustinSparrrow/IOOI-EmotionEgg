package com.iooi.report.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.common.web.ApiException;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.emotion.repository.EmotionInteractionRepository.TrendProjection;
import com.iooi.report.dto.DailyReportResponse;
import com.iooi.report.entity.DailyReportEntity;
import com.iooi.report.repository.DailyReportRepository;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link DailyReportService} 单元测试：验证 Outbox 聚合写回、异常指数退避与手动重放。
 */
@ExtendWith(MockitoExtension.class)
class DailyReportServiceTest {

    @Mock private DailyReportRepository reportRepository;
    @Mock private EmotionInteractionRepository emotionRepository;

    private DailyReportService service;

    @BeforeEach
    void setUp() {
        service = new DailyReportService(reportRepository, emotionRepository);
    }

    @Test
    void processSingleReportCountsAllEmotionsAndMarksReady() {
        LocalDate date = LocalDate.of(2026, 12, 24);
        DailyReportEntity report = new DailyReportEntity(42L, date, OffsetDateTime.parse("2026-12-24T09:00:00+08:00"));
        ReflectionTestUtils.setField(report, "id", 1L);
        when(reportRepository.findById(1L)).thenReturn(Optional.of(report));

        TrendProjection p1 = mockProjection("happy");
        TrendProjection p2 = mockProjection("happy");
        TrendProjection p3 = mockProjection("sad");
        when(emotionRepository.findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtAscIdAsc(
                eq(42L), any(), any()
        )).thenReturn(List.of(p1, p2, p3));

        boolean ok = service.processSingleReport(1L);

        assertThat(ok).isTrue();
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_READY);
        assertThat(report.getCompletedVersion()).isEqualTo(1L);
        assertThat(report.getHappyCount()).isEqualTo(2);
        assertThat(report.getSadCount()).isEqualTo(1);
        assertThat(report.getSummary()).contains("共记录 3 次情绪互动").contains("开心");
        verify(reportRepository).save(report);
    }

    @Test
    void processSingleReportMarksFailedWithBackoffOnErrorAndManualRetryResetsPending() {
        LocalDate date = LocalDate.of(2026, 12, 24);
        DailyReportEntity report = new DailyReportEntity(42L, date, OffsetDateTime.parse("2026-12-24T09:00:00+08:00"));
        ReflectionTestUtils.setField(report, "id", 2L);
        when(reportRepository.findById(2L)).thenReturn(Optional.of(report));
        when(emotionRepository.findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtAscIdAsc(
                eq(42L), any(), any()
        )).thenThrow(new RuntimeException("DB temporary timeout"));

        boolean ok = service.processSingleReport(2L);

        assertThat(ok).isFalse();
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_FAILED);
        assertThat(report.getRetryCount()).isEqualTo(1);
        assertThat(report.getLastError()).contains("DB temporary timeout");

        // 手动触发重放立刻切回 pending
        when(reportRepository.findByUserIdAndReportDate(42L, date)).thenReturn(Optional.of(report));
        service.scheduleRetry(42L, "2026-12-24");
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_PENDING);

        DailyReportResponse resp = service.getReport(42L, "2026-12-24");
        assertThat(resp.status()).isEqualTo("pending");
    }

    @Test
    void rejectsMalformedDateAndMissingReport() {
        assertThatThrownBy(() -> service.getReport(42L, "2026/12/24"))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        when(reportRepository.findByUserIdAndReportDate(42L, LocalDate.of(2026, 12, 25)))
                .thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getReport(42L, "2026-12-25"))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    private TrendProjection mockProjection(String emotion) {
        TrendProjection p = mock(TrendProjection.class);
        when(p.getEmotionLabel()).thenReturn(emotion);
        return p;
    }
}

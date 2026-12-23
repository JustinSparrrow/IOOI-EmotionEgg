package com.iooi.emotion.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.EmotionItemResponse;
import com.iooi.emotion.dto.EmotionPageResponse;
import com.iooi.emotion.dto.EmotionUploadRequest;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.entity.EmotionInteractionEntity;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.report.service.DailyReportOutboxService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link EmotionService} 单元测试：验证并发幂等三态、日期区间过滤与边界参数校验。
 */
@ExtendWith(MockitoExtension.class)
class EmotionServiceTest {

    @Mock
    private EmotionInteractionRepository repository;

    @Mock
    private DailyReportOutboxService dailyReportOutboxService;

    private EmotionService emotionService;

    @BeforeEach
    void setUp() {
        emotionService = new EmotionService(repository, dailyReportOutboxService);
    }

    @Test
    void uploadFirstTimeNormalizesLabelAndReturnsDuplicateFalse() {
        OffsetDateTime occurredAt = OffsetDateTime.parse("2026-12-24T09:30:00+08:00");
        when(repository.insertIgnoreConflict(
                eq(42L), eq(7L), eq("evt-001"), eq(occurredAt), any(OffsetDateTime.class),
                eq("今天很平静"), eq("neutral"), eq(""), eq(""), eq(""), eq("wifi"), eq("")
        )).thenReturn(Optional.of(101L));

        EmotionUploadRequest req = new EmotionUploadRequest(
                " evt-001 ", occurredAt, " 今天很平静 ", "Calm", "", "", "", "wifi"
        );
        EmotionUploadResponse resp = emotionService.upload(42L, 7L, req);

        assertThat(resp.id()).isEqualTo(101L);
        assertThat(resp.duplicate()).isFalse();
        // 首次写入成功必须在同事务标记当日日报 Outbox 为脏
        verify(dailyReportOutboxService).markReportDirty(42L, occurredAt);
    }

    @Test
    void uploadSamePayloadWithEquivalentInstantReturnsDuplicateTrue() {
        // 数据库里存的是 +08:00，重传时客户端传等价的 UTC Z 写法，仍应判定为完全一致的幂等重传
        OffsetDateTime storedTime = OffsetDateTime.parse("2026-12-24T09:30:00+08:00");
        OffsetDateTime retryTimeUtc = OffsetDateTime.parse("2026-12-24T01:30:00Z");

        EmotionInteractionEntity existing = buildEntity(101L, 42L, 7L, "evt-001", storedTime, "考了满分", "happy");
        when(repository.insertIgnoreConflict(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        when(repository.findByDeviceIdAndEventId(7L, "evt-001")).thenReturn(Optional.of(existing));

        EmotionUploadRequest retryReq = new EmotionUploadRequest(
                "evt-001", retryTimeUtc, "考了满分", "HAPPY", "", "", "", "wifi"
        );
        EmotionUploadResponse resp = emotionService.upload(42L, 7L, retryReq);

        assertThat(resp.id()).isEqualTo(101L);
        assertThat(resp.duplicate()).isTrue();
        // 幂等重传不重复推进日报版本号
        verify(dailyReportOutboxService, never()).markReportDirty(any(), any());
    }

    @Test
    void uploadTamperedPayloadForSameEventIdThrows409Conflict() {
        OffsetDateTime storedTime = OffsetDateTime.parse("2026-12-24T09:30:00+08:00");
        EmotionInteractionEntity existing = buildEntity(101L, 42L, 7L, "evt-001", storedTime, "原始内容", "happy");

        when(repository.insertIgnoreConflict(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        when(repository.findByDeviceIdAndEventId(7L, "evt-001")).thenReturn(Optional.of(existing));

        EmotionUploadRequest tampered = new EmotionUploadRequest(
                "evt-001", storedTime, "被篡改的新内容", "happy", "", "", "", "wifi"
        );

        assertThatThrownBy(() -> emotionService.upload(42L, 7L, tampered))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(apiEx.getMessage()).isEqualTo("事件编号已用于不同内容");
                });
    }

    @Test
    void listEmotionsByDateUsesShanghaiDayRangeAndValidatesPagination() {
        OffsetDateTime start = OffsetDateTime.parse("2026-12-24T00:00:00+08:00");
        OffsetDateTime end = OffsetDateTime.parse("2026-12-25T00:00:00+08:00");
        EmotionInteractionEntity row = buildEntity(
                101L, 42L, 7L, "evt-001", OffsetDateTime.parse("2026-12-24T01:30:00Z"), "早安", "happy"
        );
        when(repository.findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThanOrderByOccurredAtDescIdDesc(
                42L, start, end, PageRequest.of(0, 20)
        )).thenReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));

        EmotionPageResponse page = emotionService.listEmotions(42L, "2026-12-24", 1, 20);
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).occurredAt()).isEqualTo(OffsetDateTime.parse("2026-12-24T09:30:00+08:00"));

        // 非法分页参数与非法日期格式应返 400
        assertThatThrownBy(() -> emotionService.listEmotions(42L, "2026/12/24", 1, 20))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThatThrownBy(() -> emotionService.listEmotions(42L, null, 0, 20))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThatThrownBy(() -> emotionService.listEmotions(42L, null, 1, 101))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void getLastInteractionReturnsLatestOrThrows404() {
        EmotionInteractionEntity latest = buildEntity(
                105L, 42L, 7L, "evt-005", OffsetDateTime.parse("2026-12-24T20:00:00+08:00"), "晚安", "neutral"
        );
        when(repository.findFirstByUserIdOrderByOccurredAtDescIdDesc(42L)).thenReturn(Optional.of(latest));
        when(repository.findFirstByUserIdOrderByOccurredAtDescIdDesc(99L)).thenReturn(Optional.empty());

        EmotionItemResponse item = emotionService.getLastInteraction(42L);
        assertThat(item.id()).isEqualTo(105L);
        assertThat(item.emotionLabel()).isEqualTo("neutral");

        assertThatThrownBy(() -> emotionService.getLastInteraction(99L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    private EmotionInteractionEntity buildEntity(
            Long id, Long userId, Long deviceId, String eventId,
            OffsetDateTime occurredAt, String text, String emotionLabel
    ) {
        EmotionInteractionEntity entity = new EmotionInteractionEntity(
                userId, deviceId, eventId, occurredAt, occurredAt,
                text, emotionLabel, "", "", "", "wifi", ""
        );
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }
}

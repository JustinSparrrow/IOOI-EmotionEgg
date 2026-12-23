package com.iooi.agent.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.iooi.report.entity.DailyReportEntity;
import com.iooi.report.entity.DailyReportEntity.EmotionCounts;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

/**
 * 阶段 2 充血领域实体状态机单元测试：
 * 验证会话租约 Fencing、运行降级不变量、记忆 TTL 生命周期与合并型 Outbox 日报版本追平逻辑。
 */
class AgentDomainEntityTest {

    @Test
    void sessionLeaseEnforcesMutualExclusionExpiryTakeoverAndFencingRelease() {
        OffsetDateTime t0 = OffsetDateTime.parse("2026-12-24T10:00:00+08:00");
        AgentSessionEntity session = new AgentSessionEntity(42L, 7L, "sess-001", t0);

        // 1. 请求 A 抢占租约 15 秒 -> 版本号推进至 1
        assertThat(session.tryAcquireLease(t0, 15)).isTrue();
        assertThat(session.getLeaseVersion()).isEqualTo(1L);
        assertThat(session.isLeaseActive(t0.plusSeconds(5))).isTrue();

        // 2. 租约未过期时，请求 B 抢占失败（避免同会话并发互相覆盖）
        assertThat(session.tryAcquireLease(t0.plusSeconds(5), 15)).isFalse();
        assertThat(session.getLeaseVersion()).isEqualTo(1L);

        // 3. 租约过期后（t0 + 20s），请求 B 成功接管 -> 版本号推进至 2
        assertThat(session.tryAcquireLease(t0.plusSeconds(20), 15)).isTrue();
        assertThat(session.getLeaseVersion()).isEqualTo(2L);

        // 4. 超时慢请求 A 带着旧版本号 1 尝试释放租约 -> Fencing 校验拒绝，保护请求 B 的租约
        assertThat(session.releaseLease(1L, t0.plusSeconds(21))).isFalse();
        assertThat(session.isLeaseActive(t0.plusSeconds(21))).isTrue();

        // 5. 请求 B 带着正确版本号 2 正常释放租约
        assertThat(session.releaseLease(2L, t0.plusSeconds(22))).isTrue();
        assertThat(session.isLeaseActive(t0.plusSeconds(22))).isFalse();
    }

    @Test
    void agentRunEnforcesDegradedReasonInvariant() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-24T10:00:00+08:00");

        AgentRunEntity ok = AgentRunEntity.completed(
                1L, 101L, 42L, 7L, 2, "太棒了！", "cheerful_egg", "warm", "anim_happy_jump", now
        );
        assertThat(ok.getStatus()).isEqualTo(AgentRunEntity.STATUS_COMPLETED);
        assertThat(ok.getReason()).isEmpty();
        assertThat(ok.isDegraded()).isFalse();

        AgentRunEntity degraded = AgentRunEntity.degraded(
                1L, 102L, 42L, 7L, "timeout", 1, "我在陪着你呢～", "cheerful_egg", "calm", "anim_idle", now
        );
        assertThat(degraded.isDegraded()).isTrue();
        assertThat(degraded.getReason()).isEqualTo("timeout");

        // 降级记录不允许缺少 reason，领域模型直接拦截非法状态
        assertThatThrownBy(() -> AgentRunEntity.degraded(
                1L, 103L, 42L, 7L, "   ", 1, "兜底回复", "cheerful_egg", "calm", "anim_idle", now
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void memoryDistinguishes30DayEpisodicFromPermanentPreference() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-24T10:00:00+08:00");

        AgentMemoryEntity episodic = AgentMemoryEntity.episodic(42L, 101L, "下周数学期末考", now);
        assertThat(episodic.getMemoryType()).isEqualTo(AgentMemoryEntity.TYPE_EPISODIC);
        assertThat(episodic.isExpired(now.plusDays(29))).isFalse();
        assertThat(episodic.isExpired(now.plusDays(30))).isTrue();

        AgentMemoryEntity preference = AgentMemoryEntity.preference(42L, 101L, "喜欢打羽毛球", now);
        assertThat(preference.getMemoryType()).isEqualTo(AgentMemoryEntity.TYPE_PREFERENCE);
        assertThat(preference.getExpiresAt()).isNull();
        assertThat(preference.isExpired(now.plusYears(10))).isFalse();
    }

    @Test
    void dailyReportOutboxCoalescesVersionsAndHandlesConcurrentNewEvents() {
        OffsetDateTime t0 = OffsetDateTime.parse("2026-12-24T10:00:00+08:00");
        DailyReportEntity report = new DailyReportEntity(42L, LocalDate.of(2026, 12, 24), t0);
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_PENDING);
        assertThat(report.getVersion()).isEqualTo(1L);

        // 模拟 Worker 正在处理 v1 期间，当天又新上报了一条情绪事件 -> version 升为 2
        report.markDirty(t0.plusMinutes(1));
        assertThat(report.getVersion()).isEqualTo(2L);

        // Worker 回写 v1 的结果：因为 v1 < 当前最新 v2，所以计数更新但状态保持 pending，等待追平 v2！
        report.applyCompletedVersion(1L, new EmotionCounts(1, 0, 0, 0, 0, 0, 0), "v1摘要", t0.plusMinutes(2));
        assertThat(report.getCompletedVersion()).isEqualTo(1L);
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_PENDING);

        // Worker 追平 v2 后回写：completedVersion == version -> 流转为 ready！
        report.applyCompletedVersion(2L, new EmotionCounts(2, 0, 0, 0, 0, 0, 0), "v2摘要", t0.plusMinutes(3));
        assertThat(report.getCompletedVersion()).isEqualTo(2L);
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_READY);
        assertThat(report.getHappyCount()).isEqualTo(2);

        // 模拟失败退避与用户手动重放
        report.markFailed("LLM timeout", t0.plusMinutes(10), t0.plusMinutes(4));
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_FAILED);
        assertThat(report.getRetryCount()).isEqualTo(1);

        report.scheduleManualRetry(t0.plusMinutes(5));
        assertThat(report.getStatus()).isEqualTo(DailyReportEntity.STATUS_PENDING);
        assertThat(report.getAvailableAt()).isEqualTo(t0.plusMinutes(5));
    }
}

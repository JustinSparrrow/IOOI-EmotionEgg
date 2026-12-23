package com.iooi.agent.service;

import com.iooi.agent.entity.AgentMessageEntity;
import com.iooi.agent.entity.AgentRunEntity;
import com.iooi.agent.entity.AgentToolCallEntity;
import com.iooi.agent.repository.AgentMessageRepository;
import com.iooi.agent.repository.AgentRunRepository;
import com.iooi.agent.repository.AgentToolCallRepository;
import com.iooi.common.web.ApiException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 会话分布式租约与 Fencing 回写管理器（将「短事务数据库操作」与「长耗时 LLM 推理」彻底物理隔离开）。
 *
 * <p>执行生命周期：
 * <ol>
 *   <li>短事务 1：{@link #acquireLease} 原子抢占租约并递增 {@code lease_version} → 立即提交释放 DB 连接；</li>
 *   <li>无事务区：由 {@link AgentTurnService} 执行安全检查、动态 Prompt 组装、工具调用与 DeepSeek 推理；</li>
 *   <li>短事务 2：{@link #commitRunWithFencing} 凭 {@code lease_version} 条件更新释放租约并落库运行审计与消息。</li>
 * </ol>
 */
@Service
public class AgentSessionLeaseManager {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final String ENSURE_SESSION_SQL = """
            INSERT INTO agent_sessions (user_id, device_id, session_key, lease_version, lease_until, created_at, updated_at)
            VALUES (?, ?, ?, 0, NULL, ?, ?)
            ON CONFLICT (user_id, device_id, session_key) DO NOTHING
            """;

    private static final String ACQUIRE_LEASE_SQL = """
            UPDATE agent_sessions
            SET lease_version = lease_version + 1,
                lease_until = ?,
                updated_at = ?
            WHERE user_id = ?
              AND device_id = ?
              AND session_key = ?
              AND (lease_until IS NULL OR lease_until <= ?)
            RETURNING id, lease_version
            """;

    private static final String PREEMPT_EPOCH_SQL = """
            UPDATE agent_sessions
            SET lease_version = lease_version + 1,
                lease_until = ?,
                updated_at = ?
            WHERE user_id = ?
              AND device_id = ?
              AND session_key = ?
            RETURNING id, lease_version
            """;

    private static final String FENCING_RELEASE_SQL = """
            UPDATE agent_sessions
            SET lease_until = NULL,
                updated_at = ?
            WHERE id = ?
              AND lease_version = ?
            """;

    private static final String UPDATE_INTERACTION_REPLY_SQL = """
            UPDATE emotion_interactions
            SET agent_reply = ?
            WHERE id = ?
            """;

    private final JdbcTemplate jdbcTemplate;
    private final AgentRunRepository runRepository;
    private final AgentMessageRepository messageRepository;
    private final AgentToolCallRepository toolCallRepository;

    public AgentSessionLeaseManager(
            JdbcTemplate jdbcTemplate,
            AgentRunRepository runRepository,
            AgentMessageRepository messageRepository,
            AgentToolCallRepository toolCallRepository
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.runRepository = runRepository;
        this.messageRepository = messageRepository;
        this.toolCallRepository = toolCallRepository;
    }

    /**
     * 抢占成功的租约令牌（携带会话 ID 与单调递增 Fencing 版本号）。
     */
    public record LeaseToken(Long sessionId, long leaseVersion) {}

    /**
     * 工具调用单条审计记录（只含工具名、状态与耗时，不含敏感原文）。
     */
    public record ToolAuditRecord(String name, String status, int durationMs) {}

    /**
     * 短事务 1：确保会话记录存在，并以原子条件更新抢占租约；若当前正被其他请求占用则返回 503（附 Retry-After: 1）。
     */
    @Transactional
    public LeaseToken acquireLease(Long userId, Long deviceId, String sessionKey, long leaseSeconds) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        OffsetDateTime leaseUntil = now.plusSeconds(Math.max(5L, leaseSeconds));

        jdbcTemplate.update(ENSURE_SESSION_SQL, userId, deviceId, sessionKey, now, now);

        List<LeaseToken> acquired = jdbcTemplate.query(
                ACQUIRE_LEASE_SQL,
                (rs, rowNum) -> new LeaseToken(rs.getLong("id"), rs.getLong("lease_version")),
                leaseUntil,
                now,
                userId,
                deviceId,
                sessionKey,
                now
        );

        if (acquired.isEmpty()) {
            throw ApiException.serviceUnavailable("当前会话正在处理中，请稍后重试", 1);
        }
        return acquired.get(0);
    }

    /**
     * Barge-In 语音随时打断专用：无条件推进会话代次 {@code lease_version + 1} 抢占新 Epoch，
     * 旧代次流在检测到版本号落后后会自动优雅中止且绝不覆盖新状态。
     */
    @Transactional
    public LeaseToken preemptEpoch(Long userId, Long deviceId, String sessionKey, long leaseSeconds) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        OffsetDateTime leaseUntil = now.plusSeconds(Math.max(10L, leaseSeconds));

        jdbcTemplate.update(ENSURE_SESSION_SQL, userId, deviceId, sessionKey, now, now);

        List<LeaseToken> preempted = jdbcTemplate.query(
                PREEMPT_EPOCH_SQL,
                (rs, rowNum) -> new LeaseToken(rs.getLong("id"), rs.getLong("lease_version")),
                leaseUntil,
                now,
                userId,
                deviceId,
                sessionKey
        );
        if (preempted.isEmpty()) {
            throw new IllegalStateException("Failed to preempt session epoch for sessionKey=" + sessionKey);
        }
        return preempted.get(0);
    }

    /**
     * 讨论模式持久化：按 Fencing Token 校验代次后，将本轮用户发言与每位已开口小人的台词（带角色标签）原子落库。
     */
    @Transactional
    public AgentRunEntity commitDiscussionWithFencing(
            LeaseToken lease,
            AgentRunEntity runEntity,
            String userMessageText,
            List<String> taggedAssistantMessages,
            List<ToolAuditRecord> toolAudits,
            boolean releaseLease
    ) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        if (releaseLease) {
            int released = jdbcTemplate.update(FENCING_RELEASE_SQL, now, lease.sessionId(), lease.leaseVersion());
            if (released == 0) {
                return null;
            }
        }

        AgentRunEntity savedRun = runRepository.saveAndFlush(runEntity);
        messageRepository.save(AgentMessageEntity.userMessage(lease.sessionId(), savedRun.getId(), userMessageText, now));
        if (taggedAssistantMessages != null) {
            for (String tagged : taggedAssistantMessages) {
                if (tagged != null && !tagged.isBlank()) {
                    messageRepository.save(AgentMessageEntity.assistantMessage(lease.sessionId(), savedRun.getId(), tagged, now));
                }
            }
        }
        if (toolAudits != null) {
            for (ToolAuditRecord audit : toolAudits) {
                toolCallRepository.save(new AgentToolCallEntity(
                        savedRun.getId(), audit.name(), audit.status(), audit.durationMs(), now
                ));
            }
        }
        jdbcTemplate.update(UPDATE_INTERACTION_REPLY_SQL, savedRun.getReply(), savedRun.getInteractionId());
        return savedRun;
    }

    /**
     * 短事务 2：凭 Fencing Token 校验租约归属后，原子回写运行记录、对话历史、工具审计并同步情绪事件回复。
     *
     * <p>若推理超时期间租约已被新请求接管（{@code lease_version} 不匹配），本事务直接拒绝落库并抛 503，
     * 彻底杜绝过期慢请求覆盖最新对话状态。
     */
    @Transactional
    public AgentRunEntity commitRunWithFencing(
            LeaseToken lease,
            AgentRunEntity runEntity,
            String userMessageText,
            List<ToolAuditRecord> toolAudits
    ) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        int released = jdbcTemplate.update(FENCING_RELEASE_SQL, now, lease.sessionId(), lease.leaseVersion());
        if (released == 0) {
            throw ApiException.serviceUnavailable("会话处理超时，请用原事件编号重试", 1);
        }

        AgentRunEntity savedRun = runRepository.saveAndFlush(runEntity);
        messageRepository.save(AgentMessageEntity.userMessage(lease.sessionId(), savedRun.getId(), userMessageText, now));
        messageRepository.save(AgentMessageEntity.assistantMessage(lease.sessionId(), savedRun.getId(), savedRun.getReply(), now));

        if (toolAudits != null) {
            for (ToolAuditRecord audit : toolAudits) {
                toolCallRepository.save(new AgentToolCallEntity(
                        savedRun.getId(), audit.name(), audit.status(), audit.durationMs(), now
                ));
            }
        }

        jdbcTemplate.update(UPDATE_INTERACTION_REPLY_SQL, savedRun.getReply(), savedRun.getInteractionId());
        return savedRun;
    }

    /**
     * 异常兜底释放租约（仅在版本号仍匹配时释放，绝不误伤他人的新租约）。
     */
    @Transactional
    public void releaseLeaseQuietly(LeaseToken lease) {
        if (lease == null) {
            return;
        }
        jdbcTemplate.update(FENCING_RELEASE_SQL, OffsetDateTime.now(SHANGHAI), lease.sessionId(), lease.leaseVersion());
    }
}

package com.iooi.agent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * 设备对话会话与分布式租约实体（映射 {@code agent_sessions} 表）。
 *
 * <p>为什么需要租约而不是直接加数据库行锁（{@code SELECT ... FOR UPDATE}）？
 * <ul>
 *   <li>大模型推理耗时 2~10 秒，行锁会一直占用数据库连接直至连接池耗尽；</li>
 *   <li>改用「短事务抢占租约（递增 {@code leaseVersion} + 设置 {@code leaseUntil}）→ 立刻释放 DB 连接 →
 *       无事务推理 → 凭 {@code leaseVersion} Fencing 回写」后，既能防止同会话并发乱序覆盖，又不阻塞连接池。</li>
 * </ul>
 */
@Entity
@Table(name = "agent_sessions")
public class AgentSessionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    @Column(name = "session_key", nullable = false, length = 80)
    private String sessionKey;

    /**
     * 单调递增 Fencing Token：每次抢占租约自增 1，回写结果时必须校验版本号未变。
     */
    @Column(name = "lease_version", nullable = false)
    private long leaseVersion = 0L;

    /**
     * 当前租约过期时刻；为 null 或早于当前时刻表示空闲/已超时可被新请求接管。
     */
    @Column(name = "lease_until")
    private OffsetDateTime leaseUntil;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected AgentSessionEntity() {
    }

    public AgentSessionEntity(Long userId, Long deviceId, String sessionKey, OffsetDateTime now) {
        this.userId = userId;
        this.deviceId = deviceId;
        this.sessionKey = sessionKey;
        this.leaseVersion = 0L;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Long getDeviceId() {
        return deviceId;
    }

    public String getSessionKey() {
        return sessionKey;
    }

    public long getLeaseVersion() {
        return leaseVersion;
    }

    public OffsetDateTime getLeaseUntil() {
        return leaseUntil;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    /**
     * 判断当前会话租约是否正被其他请求有效持有（未过期）。
     */
    public boolean isLeaseActive(OffsetDateTime now) {
        return leaseUntil != null && leaseUntil.toInstant().isAfter(now.toInstant());
    }

    /**
     * 尝试在领域对象内抢占租约：仅当租约空闲或已过期时推进版本号并延长租期。
     *
     * @return {@code true} 表示抢占成功，{@code false} 表示正被其他请求占用
     */
    public boolean tryAcquireLease(OffsetDateTime now, long leaseDurationSeconds) {
        if (isLeaseActive(now)) {
            return false;
        }
        this.leaseVersion += 1;
        this.leaseUntil = now.plusSeconds(leaseDurationSeconds);
        this.updatedAt = now;
        return true;
    }

    /**
     * 凭 Fencing 版本号安全释放租约：仅当版本号匹配时才清空 {@code leaseUntil}，避免误释他人的新租约。
     */
    public boolean releaseLease(long expectedVersion, OffsetDateTime now) {
        if (this.leaseVersion != expectedVersion) {
            return false;
        }
        this.leaseUntil = null;
        this.updatedAt = now;
        return true;
    }
}

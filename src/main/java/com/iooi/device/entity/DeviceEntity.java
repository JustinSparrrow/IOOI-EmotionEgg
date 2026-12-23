package com.iooi.device.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * 情绪蛋硬件设备实体（映射 PostgreSQL {@code devices} 表）。
 *
 * <p>采用轻量级充血设计：不暴露裸 {@code setRevokedAt}，而是通过 {@link #revoke(OffsetDateTime)}
 * 与 {@link #isRevoked()} 维护设备撤销状态的业务不变量；数据库仅保存 Token 的 SHA-256 摘要，不存明文。
 */
@Entity
@Table(name = "devices")
public class DeviceEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "name", nullable = false, length = 80)
    private String name;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    @Column(name = "revoked_at")
    private OffsetDateTime revokedAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected DeviceEntity() {
    }

    public DeviceEntity(Long userId, String name, String tokenHash, OffsetDateTime createdAt) {
        this.userId = userId;
        this.name = name;
        this.tokenHash = tokenHash;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getName() {
        return name;
    }

    public String getTokenHash() {
        return tokenHash;
    }

    public OffsetDateTime getRevokedAt() {
        return revokedAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    /**
     * 判断设备凭证是否已被撤销（非空即失效）。
     */
    public boolean isRevoked() {
        return revokedAt != null;
    }

    /**
     * 撤销设备凭证：采用幂等语义，若已撤销则保留首次撤销时间，不被重复覆盖。
     */
    public void revoke(OffsetDateTime now) {
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }
}

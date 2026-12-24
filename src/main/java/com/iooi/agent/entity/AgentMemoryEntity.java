package com.iooi.agent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * 长期记忆实体（映射 {@code agent_memories} 表）。
 *
 * <p>区分两类记忆生命周期：
 * <ul>
 *   <li>{@code episodic}（情景记忆）：记录近期事件片段（如“下周有数学期末考”），默认 30 天自然过期；</li>
 *   <li>{@code preference}（长期偏好）：记录稳定个人偏好（如“喜欢打羽毛球”），{@code expiresAt = null} 长期有效。</li>
 * </ul>
 */
@Entity
@Table(name = "agent_memories")
public class AgentMemoryEntity {

    public static final String TYPE_EPISODIC = "episodic";
    public static final String TYPE_PREFERENCE = "preference";
    public static final long EPISODIC_TTL_DAYS = 30L;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "source_interaction_id")
    private Long sourceInteractionId;

    @Column(name = "memory_type", nullable = false, length = 16)
    private String memoryType;

    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    @Column(name = "expires_at")
    private OffsetDateTime expiresAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected AgentMemoryEntity() {
    }

    private AgentMemoryEntity(
            Long userId,
            Long sourceInteractionId,
            String memoryType,
            String content,
            OffsetDateTime expiresAt,
            OffsetDateTime now
    ) {
        this.userId = userId;
        this.sourceInteractionId = sourceInteractionId;
        this.memoryType = memoryType;
        this.content = content;
        this.expiresAt = expiresAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /**
     * 创建一条 30 天自动过期的情景记忆。
     */
    public static AgentMemoryEntity episodic(
            Long userId,
            Long sourceInteractionId,
            String content,
            OffsetDateTime now
    ) {
        return new AgentMemoryEntity(
                userId, sourceInteractionId, TYPE_EPISODIC, content, now.plusDays(EPISODIC_TTL_DAYS), now
        );
    }

    /**
     * 创建一条长期有效的个人偏好记忆（永不过期，除非用户主动删除遗忘）。
     */
    public static AgentMemoryEntity preference(
            Long userId,
            Long sourceInteractionId,
            String content,
            OffsetDateTime now
    ) {
        return new AgentMemoryEntity(
                userId, sourceInteractionId, TYPE_PREFERENCE, content, null, now
        );
    }

    /**
     * 判断本条记忆在指定时刻是否已经过期。
     */
    public boolean isExpired(OffsetDateTime now) {
        return expiresAt != null && !expiresAt.toInstant().isAfter(now.toInstant());
    }

    /**
     * 语义去重命中已有记忆时刷新内容与生命周期（若从情景升级为偏好则移除过期时间）。
     */
    public void refreshFromExtraction(
            String updatedContent,
            String updatedType,
            Long latestInteractionId,
            OffsetDateTime now
    ) {
        if (updatedContent != null && !updatedContent.isBlank()) {
            this.content = updatedContent.trim();
        }
        if (TYPE_PREFERENCE.equals(updatedType)) {
            this.memoryType = TYPE_PREFERENCE;
            this.expiresAt = null;
        } else if (TYPE_EPISODIC.equals(this.memoryType)) {
            this.expiresAt = now.plusDays(EPISODIC_TTL_DAYS);
        }
        if (latestInteractionId != null) {
            this.sourceInteractionId = latestInteractionId;
        }
        this.updatedAt = now;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Long getSourceInteractionId() {
        return sourceInteractionId;
    }

    public String getMemoryType() {
        return memoryType;
    }

    public String getContent() {
        return content;
    }

    public OffsetDateTime getExpiresAt() {
        return expiresAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}

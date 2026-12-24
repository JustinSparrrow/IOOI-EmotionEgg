package com.iooi.agent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/**
 * 用户自定义声纹库实体（对应 PostgreSQL {@code voice_profiles} 表）。
 *
 * <p>声纹与 Agent 角色完全解耦：用户上传/录制 5~15 秒参考干声并自由命名后，
 * 任意 Agent 均可在管理台下拉绑定该声纹，并叠加各自不同的情绪指令实现“一人千面”。
 */
@Entity
@Table(name = "voice_profiles")
public class VoiceProfileEntity {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_READY = "ready";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    @Column(name = "description", nullable = false, length = 255)
    private String description;

    @Column(name = "audio_path", nullable = false, length = 1024)
    private String audioPath;

    @Column(name = "voiceprint_path", nullable = false, length = 1024)
    private String voiceprintPath;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected VoiceProfileEntity() {
        // JPA 规范要求的无参构造器
    }

    public static VoiceProfileEntity create(
            Long userId,
            String name,
            String description,
            String audioPath,
            OffsetDateTime now
    ) {
        VoiceProfileEntity entity = new VoiceProfileEntity();
        entity.userId = userId;
        entity.name = name;
        entity.description = description == null ? "" : description;
        entity.audioPath = audioPath;
        entity.voiceprintPath = "";
        entity.status = STATUS_PENDING;
        entity.createdAt = now;
        entity.updatedAt = now;
        return entity;
    }

    /**
     * 标记声纹向量（{@code .spk.pt}）已提取完成，可零开销复用。
     */
    public void markVoiceprintReady(String voiceprintPath, OffsetDateTime now) {
        this.voiceprintPath = voiceprintPath == null ? "" : voiceprintPath;
        this.status = STATUS_READY;
        this.updatedAt = now;
    }

    /**
     * 修改声纹名称与备注。
     */
    public void rename(String newName, String newDescription, OffsetDateTime now) {
        this.name = newName;
        if (newDescription != null) {
            this.description = newDescription;
        }
        this.updatedAt = now;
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

    public String getDescription() {
        return description;
    }

    public String getAudioPath() {
        return audioPath;
    }

    public String getVoiceprintPath() {
        return voiceprintPath;
    }

    public String getStatus() {
        return status;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}

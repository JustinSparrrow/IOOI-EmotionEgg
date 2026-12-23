package com.iooi.user.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

@Entity
@Table(name = "users")
public class UserEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "username", nullable = false, unique = true, length = 64)
    private String username;

    @Column(name = "email", nullable = false, length = 128)
    private String email = "";

    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @Column(name = "signature", nullable = false, length = 255)
    private String signature = "";

    @Column(name = "avatar", nullable = false, length = 512)
    private String avatar = "";

    @Column(name = "memory_paused", nullable = false)
    private boolean memoryPaused = false;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected UserEntity() {
    }

    public UserEntity(String username, String email, String passwordHash, OffsetDateTime now) {
        this.username = username;
        this.email = email == null ? "" : email;
        this.passwordHash = passwordHash;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getSignature() {
        return signature;
    }

    public String getAvatar() {
        return avatar;
    }

    public boolean isMemoryPaused() {
        return memoryPaused;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void updateProfile(String signature, String avatar, OffsetDateTime now) {
        this.signature = signature == null ? "" : signature;
        this.avatar = avatar == null ? "" : avatar;
        this.updatedAt = now;
    }

    public void setMemoryPaused(boolean memoryPaused, OffsetDateTime now) {
        this.memoryPaused = memoryPaused;
        this.updatedAt = now;
    }
}

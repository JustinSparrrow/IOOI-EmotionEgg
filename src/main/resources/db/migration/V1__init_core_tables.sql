-- =====================================================================
-- V1: 初始化阶段 1 核心表（用户、设备、情绪交互事件）
-- 原则：所有约束（唯一键、外键、长度检查）由数据库兜底，不单靠代码防线
-- =====================================================================

CREATE TABLE users (
    id            BIGSERIAL    PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL,
    email         VARCHAR(128) NOT NULL DEFAULT '',
    password_hash VARCHAR(100) NOT NULL,
    signature     VARCHAR(255) NOT NULL DEFAULT '',
    avatar        VARCHAR(512) NOT NULL DEFAULT '',
    memory_paused BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_users_username UNIQUE (username)
);

CREATE TABLE devices (
    id         BIGSERIAL   PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES users (id),
    name       VARCHAR(80) NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    revoked_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_devices_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_devices_token_hash_len CHECK (char_length(token_hash) = 64)
);

CREATE INDEX idx_devices_user_id ON devices (user_id);

CREATE TABLE emotion_interactions (
    id                BIGSERIAL     PRIMARY KEY,
    user_id           BIGINT        NOT NULL REFERENCES users (id),
    device_id         BIGINT        NOT NULL REFERENCES devices (id),
    event_id          VARCHAR(128)  NOT NULL,
    occurred_at       TIMESTAMPTZ   NOT NULL,
    received_at       TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    text              TEXT          NOT NULL,
    emotion_label     VARCHAR(16)   NOT NULL,
    suggestion        TEXT          NOT NULL DEFAULT '',
    audio_path        VARCHAR(1024) NOT NULL DEFAULT '',
    video_path        VARCHAR(1024) NOT NULL DEFAULT '',
    network_state     VARCHAR(32)   NOT NULL DEFAULT '',
    agent_session_key VARCHAR(80)   NOT NULL DEFAULT '',
    agent_reply       TEXT          NOT NULL DEFAULT '',
    CONSTRAINT uk_emotion_device_event UNIQUE (device_id, event_id)
);

-- 覆盖“按用户时间范围聚合统计”与“倒序分页查明细”
CREATE INDEX idx_emotion_user_occurred
    ON emotion_interactions (user_id, occurred_at DESC, id DESC);

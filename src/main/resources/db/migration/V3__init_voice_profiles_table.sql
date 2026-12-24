-- =====================================================================
-- V3: 自定义声纹库表（voice_profiles）
-- 设计目标：
--   1. 将“音色声纹”与“Agent 角色”解耦，支持用户自由命名（如“我的原声”“温柔电台音”）；
--   2. 上传/录制 5~15 秒参考干声后，可预提取 CosyVoice 2 声纹特征文件（.spk.pt），
--      实现像变声器一样在管理台下拉自选、多小人复用同一声纹+不同情绪指令。
-- =====================================================================

CREATE TABLE voice_profiles (
    id              BIGSERIAL     PRIMARY KEY,
    user_id         BIGINT        NOT NULL REFERENCES users (id),
    name            VARCHAR(64)   NOT NULL,
    description     VARCHAR(255)  NOT NULL DEFAULT '',
    audio_path      VARCHAR(1024) NOT NULL,
    voiceprint_path VARCHAR(1024) NOT NULL DEFAULT '',
    status          VARCHAR(24)   NOT NULL DEFAULT 'pending',
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_voice_profiles_user_name UNIQUE (user_id, name),
    CONSTRAINT chk_voice_profiles_status CHECK (status IN ('pending', 'ready'))
);

CREATE INDEX idx_voice_profiles_user_created
    ON voice_profiles (user_id, created_at DESC, id DESC);

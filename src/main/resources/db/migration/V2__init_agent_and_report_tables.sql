-- =====================================================================
-- V2: 阶段 2 核心表（会话租约、运行审计、短期消息、工具审计、长期记忆、合并型 Outbox 日报）
-- 设计原则：
--   1. 用数据库唯一键与 CHECK 约束兜底状态机合法性，绝不单靠应用层 if 判断；
--   2. 所有时间字段使用 TIMESTAMPTZ，业务日维度使用 DATE（按 Asia/Shanghai 归属）；
--   3. 为高频查询和 Outbox 扫表建立精准索引（含 PostgreSQL 部分索引）。
-- =====================================================================

-- 1. 设备对话会话与分布式租约表
--    核心机制：通过 (lease_version 单调递增版本号 + lease_until 过期时间) 实现无长事务并发控制
CREATE TABLE agent_sessions (
    id            BIGSERIAL   PRIMARY KEY,
    user_id       BIGINT      NOT NULL REFERENCES users (id),
    device_id     BIGINT      NOT NULL REFERENCES devices (id),
    session_key   VARCHAR(80) NOT NULL,
    lease_version BIGINT      NOT NULL DEFAULT 0,
    lease_until   TIMESTAMPTZ NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_agent_sessions_scope UNIQUE (user_id, device_id, session_key),
    CONSTRAINT chk_agent_sessions_lease_version CHECK (lease_version >= 0)
);

-- 2. 单次对话运行结果与可靠性状态机表
--    一个情绪事件（interaction_id）至多对应一次运行记录，记录 completed / degraded + 降级原因
CREATE TABLE agent_runs (
    id             BIGSERIAL   PRIMARY KEY,
    session_id     BIGINT      NOT NULL REFERENCES agent_sessions (id),
    interaction_id BIGINT      NOT NULL REFERENCES emotion_interactions (id),
    user_id        BIGINT      NOT NULL REFERENCES users (id),
    device_id      BIGINT      NOT NULL REFERENCES devices (id),
    status         VARCHAR(16) NOT NULL,
    reason         VARCHAR(64) NOT NULL DEFAULT '',
    steps          INT         NOT NULL DEFAULT 1,
    reply          TEXT        NOT NULL,
    persona        VARCHAR(64) NOT NULL DEFAULT 'cheerful_egg',
    tone           VARCHAR(32) NOT NULL DEFAULT 'warm',
    asset_id       VARCHAR(64) NOT NULL DEFAULT 'anim_idle',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_agent_runs_interaction UNIQUE (interaction_id),
    CONSTRAINT chk_agent_runs_status CHECK (status IN ('completed', 'degraded')),
    CONSTRAINT chk_agent_runs_steps CHECK (steps >= 1)
);

CREATE INDEX idx_agent_runs_user_created
    ON agent_runs (user_id, created_at DESC, id DESC);

-- 3. 短期对话历史表（按会话倒序召回最近 N 轮上下文）
CREATE TABLE agent_messages (
    id         BIGSERIAL   PRIMARY KEY,
    session_id BIGINT      NOT NULL REFERENCES agent_sessions (id),
    run_id     BIGINT      NOT NULL REFERENCES agent_runs (id),
    role       VARCHAR(16) NOT NULL,
    content    TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_agent_messages_role CHECK (role IN ('user', 'assistant'))
);

CREATE INDEX idx_agent_messages_session_created
    ON agent_messages (session_id, created_at DESC, id DESC);

-- 4. 工具调用隐私审计表
--    隐私最小化：仅记录工具名、执行状态与耗时，严禁落库用户敏感原始入参或查询结果
CREATE TABLE agent_tool_calls (
    id          BIGSERIAL   PRIMARY KEY,
    run_id      BIGINT      NOT NULL REFERENCES agent_runs (id),
    tool_name   VARCHAR(64) NOT NULL,
    status      VARCHAR(16) NOT NULL,
    duration_ms INT         NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_agent_tool_calls_status CHECK (status IN ('ok', 'error', 'timeout')),
    CONSTRAINT chk_agent_tool_calls_duration CHECK (duration_ms >= 0)
);

CREATE INDEX idx_agent_tool_calls_run_id
    ON agent_tool_calls (run_id, id ASC);

-- 5. 长期记忆表（区分 30 天情景记忆 episodic 与永不过期偏好记忆 preference）
--    阶段 4 升级 pgvector 时只需通过 Flyway V3/V4 追加 embedding vector 列与 HNSW 索引
CREATE TABLE agent_memories (
    id                    BIGSERIAL   PRIMARY KEY,
    user_id               BIGINT      NOT NULL REFERENCES users (id),
    source_interaction_id BIGINT      NULL REFERENCES emotion_interactions (id),
    memory_type           VARCHAR(16) NOT NULL,
    content               TEXT        NOT NULL,
    expires_at            TIMESTAMPTZ NULL,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_agent_memories_type CHECK (memory_type IN ('episodic', 'preference'))
);

CREATE INDEX idx_agent_memories_user_expires
    ON agent_memories (user_id, expires_at, id DESC);

-- 6. 每日情绪统计与合并型异步 Outbox 表
--    核心机制：同一天多条新事件仅递增 version 合并为一条待处理任务；Redis 宕机后扫表即可追平
CREATE TABLE daily_reports (
    id                BIGSERIAL    PRIMARY KEY,
    user_id           BIGINT       NOT NULL REFERENCES users (id),
    report_date       DATE         NOT NULL,
    status            VARCHAR(16)  NOT NULL DEFAULT 'pending',
    version           BIGINT       NOT NULL DEFAULT 1,
    completed_version BIGINT       NOT NULL DEFAULT 0,
    happy_count       INT          NOT NULL DEFAULT 0,
    sad_count         INT          NOT NULL DEFAULT 0,
    angry_count       INT          NOT NULL DEFAULT 0,
    neutral_count     INT          NOT NULL DEFAULT 0,
    fear_count        INT          NOT NULL DEFAULT 0,
    disgust_count     INT          NOT NULL DEFAULT 0,
    surprise_count    INT          NOT NULL DEFAULT 0,
    summary           TEXT         NOT NULL DEFAULT '',
    retry_count       INT          NOT NULL DEFAULT 0,
    last_error        VARCHAR(255) NOT NULL DEFAULT '',
    available_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_daily_reports_user_date UNIQUE (user_id, report_date),
    CONSTRAINT chk_daily_reports_status CHECK (status IN ('pending', 'ready', 'failed')),
    CONSTRAINT chk_daily_reports_version CHECK (version >= 1 AND completed_version >= 0)
);

-- PostgreSQL 部分索引：只索引待处理/待重试的少数活跃任务，历史 ready 数据完全不占索引空间
CREATE INDEX idx_daily_reports_outbox_scan
    ON daily_reports (status, available_at)
    WHERE status IN ('pending', 'failed');

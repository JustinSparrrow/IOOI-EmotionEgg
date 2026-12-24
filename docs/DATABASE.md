# IOOI 情绪蛋（Java 版）数据库设计文档

> 数据库：PostgreSQL 16（阶段 4 切换 `pgvector/pgvector:pg16` 开启向量扩展）。  
> 迁移工具：**Flyway**（版本化 SQL 存放于 `src/main/resources/db/migration/`），严禁使用 Hibernate `ddl-auto=update`。

---

## 一、表结构总览（按建设阶段划分）

| 表名 | 建设阶段 | 核心职责 | 关联的硬核工程设计 |
|---|---|---|---|
| `users` | 阶段 1 (V1) | 用户账号、密码哈希、个人资料、记忆开关 | JWT 无状态认证基座 |
| `devices` | 阶段 1 (V1) | 用户绑定的情绪蛋硬件、Token 摘要、撤销时间 | 双认证体系（明文只返一次、库存 SHA-256、可撤销） |
| `emotion_interactions` | 阶段 1 (V1) | 情绪事件主表（上报 & 对话原始事件） | `(device_id, event_id)` 联合唯一幂等约束 + 时区趋势聚合 |
| `daily_reports` | 阶段 1/2 (V1/V2) | 每日情绪统计与异步任务合并 Outbox 表 | 事件与任务同事务落库，Redis 挂了不丢任务 |
| `agent_sessions` | 阶段 2 (V2) | 设备对话会话与分布式租约状态 | **先落库后推理 + 会话租约 (`lease_version` + `lease_until`)** |
| `agent_runs` | 阶段 2 (V2) | 每次对话的执行结果、状态机、降级原因 | AI 可靠性状态机（`completed / degraded + reason`） |
| `agent_messages` | 阶段 2 (V2) | 短期对话历史（user / assistant 回合） | 上下文召回 |
| `agent_tool_calls` | 阶段 2 (V2) | 工具调用审计日志（仅存名称/状态/耗时） | 可观测性与隐私保护（不存原始敏感入参/结果） |
| `agent_memories` | 阶段 2→4 (V2/V4) | 情景记忆（30天）与长期偏好记忆 | `embedding vector(512)` + **HNSW 余弦索引** + 后台异步语义去重提炼 |
| `voice_profiles` | 阶段 3 (V3) | 用户自定义声纹资产库（干声路径 + `.spk.pt` 缓存） | 声纹与角色解耦，支持跨 Agent 零延迟复用 |

---

## 二、阶段 1 核心表详细设计（对应 Flyway `V1__init_core_tables.sql`）

### 1. `users`（用户表）
| 字段名 | 类型 | 约束 | 说明 |
|---|---|---|---|
| `id` | `BIGSERIAL` | `PRIMARY KEY` | 用户主键 |
| `username` | `VARCHAR(64)` | `NOT NULL UNIQUE` | 登录用户名（唯一索引） |
| `email` | `VARCHAR(128)` | `NOT NULL DEFAULT ''` | 邮箱（可选） |
| `password_hash` | `VARCHAR(100)` | `NOT NULL` | BCrypt 加盐哈希（绝不存明文） |
| `signature` | `VARCHAR(255)` | `NOT NULL DEFAULT ''` | 个性签名 |
| `avatar` | `VARCHAR(512)` | `NOT NULL DEFAULT ''` | 头像 URL |
| `memory_paused` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 是否暂停 AI 自动记忆 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 注册时间 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 更新时间 |

### 2. `devices`（设备表）
| 字段名 | 类型 | 约束 | 说明 |
|---|---|---|---|
| `id` | `BIGSERIAL` | `PRIMARY KEY` | 设备主键 |
| `user_id` | `BIGINT` | `NOT NULL REFERENCES users(id)` | 所属用户（外键 + 索引 `idx_devices_user_id`） |
| `name` | `VARCHAR(80)` | `NOT NULL` | 设备名称 |
| `token_hash` | `CHAR(64)` | `NOT NULL UNIQUE` | 设备 Token 的 SHA-256 十六进制摘要（唯一索引） |
| `revoked_at` | `TIMESTAMPTZ` | `NULL` | 撤销时间；`NULL` 表示有效，非空表示已撤销 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 绑定时间 |

> **安全设计要点**：鉴权时查询 `WHERE token_hash = ? AND revoked_at IS NULL`。即使数据库拖库泄露，攻击者也无法从 SHA-256 反推出原始的 `egg_...` 凭证。

### 3. `emotion_interactions`（情绪交互事件表）
| 字段名 | 类型 | 约束 | 说明 |
|---|---|---|---|
| `id` | `BIGSERIAL` | `PRIMARY KEY` | 事件主键 |
| `user_id` | `BIGINT` | `NOT NULL REFERENCES users(id)` | 所属用户（冗余自 device，避免统计每次 JOIN） |
| `device_id` | `BIGINT` | `NOT NULL REFERENCES devices(id)` | 上报设备 ID |
| `event_id` | `VARCHAR(128)` | `NOT NULL` | 设备端生成的事件唯一编号（用于断网重传幂等） |
| `occurred_at` | `TIMESTAMPTZ` | `NOT NULL` | 情绪实际发生时间（统计以该字段为准，而非入库时间） |
| `received_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT NOW()` | 服务端实际接收时间 |
| `text` | `TEXT` | `NOT NULL` | 用户表达的文本内容 |
| `emotion_label` | `VARCHAR(16)` | `NOT NULL` | 归一化后的 7 类情绪标签之一 |
| `suggestion` | `TEXT` | `NOT NULL DEFAULT ''` | 情绪建议或缓存的展示文本 |
| `audio_path` | `VARCHAR(1024)` | `NOT NULL DEFAULT ''` | 语音文件路径（阶段 5 扩展） |
| `video_path` | `VARCHAR(1024)` | `NOT NULL DEFAULT ''` | 视频文件路径（预留） |
| `network_state` | `VARCHAR(32)` | `NOT NULL DEFAULT ''` | 上报时设备网络状态（wifi/4g/offline_sync） |
| `agent_session_key` | `VARCHAR(80)` | `NOT NULL DEFAULT ''` | 若由对话触发，记录关联的 `session_key` |
| `agent_reply` | `TEXT` | `NOT NULL DEFAULT ''` | AI 最终回复文本 |

**关键索引设计**：
1. `uk_emotion_device_event UNIQUE (device_id, event_id)`
   - **数据库层兜底并发幂等**：配合 PostgreSQL `INSERT ... ON CONFLICT (device_id, event_id) DO NOTHING`，彻底杜绝高并发重传导致的重复计数与竞态问题。
2. `idx_emotion_user_occurred (user_id, occurred_at DESC, id DESC)`
   - 精准命中“某用户按时间范围查询趋势统计”与“历史记录倒序分页”，避免全表扫描与文件排序（filesort）。

---

## 三、阶段 2~4 扩展表详细说明（对应 Flyway V2 / V3 / V4）

1. **`daily_reports`（V2 · 合并型异步 Outbox 表）**
   - 唯一键 `(user_id, report_date)`，通过 `version` 与 `completed_version` 对比判断状态（`pending / ready / failed`），配合 PostgreSQL 部分索引 `idx_daily_reports_outbox_scan` 与 `available_at` 实现失败退避重试与 Redis 宕机后的扫表追平。
2. **`agent_sessions`（V2 · 会话租约表）**
   - 唯一键 `(user_id, device_id, session_key)`，通过单调递增 `lease_version`（Fencing Token）与 `lease_until` 实现无长事务并发控制，并在 Stage 3 复用为多小人讨论 Barge-In 打断代次号（Epoch）。
3. **`agent_runs` / `agent_messages` / `agent_tool_calls`（V2 · 运行审计与短期记忆）**
   - `agent_runs.interaction_id` 唯一约束保证一个事件至多对应一次运行记录；记录 `status (completed/degraded)`、`reason`、`steps`、`persona`、`tone`、`asset_id`；`agent_tool_calls` 严格遵守隐私最小化，仅落库工具名、状态与耗时。
4. **`voice_profiles`（V3 · 自定义声纹库表）**
   - 关联 `user_id`，保存用户上传的 5~10 秒干声路径 `audio_path` 与 CosyVoice 2 预提取的持久化声纹特征路径 `voiceprint_path`（`.spk.pt`），支持多角色自由绑定与一键换声。
5. **`agent_memories`（V2 + V4 · pgvector 长期记忆表）**
   - 区分 `memory_type`（`episodic` 30 天自然过期 vs `preference` 长期偏好）；
   - V4 开启 `CREATE EXTENSION IF NOT EXISTS vector`，追加 `embedding vector(512)` 列与 HNSW 余弦索引 `idx_agent_memories_embedding_hnsw USING hnsw (embedding vector_cosine_ops)`；
   - 由本地 CPU `bge-small-zh-v1.5`（或兼容 OpenAI Embedding API）生成 512 维归一化向量，写入时自动语义去重合并，检索时执行 `embedding <=> CAST(:queryVector AS vector)` 毫秒级召回。

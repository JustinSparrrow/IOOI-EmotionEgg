# IOOI 情绪蛋（Java 版）API 契约文档

> 本文档整理自原 Go 后端 (`emotion_database`) 并适配 Java Spring Boot 4 重构规划，作为前后端、设备模拟器与自动化测试的统一契约。

---

## 一、通用约定

### 1. 基础地址与端口
- 本地默认：`http://127.0.0.1:18080`（可通过环境变量 `SERVER_PORT` 修改）
- 数据格式：`Content-Type: application/json; charset=utf-8`
- 时区规范：所有日期统计、时间展示统一采用 **`Asia/Shanghai`**（`+08:00`），数据库内部存 `TIMESTAMPTZ`。

### 2. 双认证体系（核心安全设计）

| 认证类型 | 请求头 | 适用范围 | 原理与安全设计 |
|---|---|---|---|
| **用户认证（JWT）** | `Authorization: Bearer <jwt>` | App / Web 用户接口（设备管理、查趋势、查日报、管记忆） | HS256 对称签名，无状态；JWT 中携带 `user_id`，**所有查询强绑定 `user_id` 防越权** |
| **设备认证（Device Token）** | `Authorization: Bearer egg_<64位hex>` | 硬件设备 / 模拟器接口（上报情绪、发起对话） | 绑定设备时生成 32 字节随机数，**明文只返回一次**；库中仅存 SHA-256 摘要，支持随时撤销 |

### 3. 统一错误响应格式
除 `204 No Content` 外，异常统一由 `@RestControllerAdvice` 拦截，返回标准 HTTP 状态码与 JSON：
```json
{
  "code": "CONFLICT",
  "message": "事件编号已用于不同内容",
  "timestamp": "2026-12-24T00:25:00+08:00"
}
```
常用 HTTP 状态码：
- `200 OK`：查询/更新成功，或幂等重复上报命中相同内容
- `201 Created`：资源创建成功（绑定设备、新增记忆等）
- `202 Accepted`：异步重试任务已受理
- `204 No Content`：删除/撤销/偏好更新成功
- `400 Bad Request`：DTO 参数校验失败（`@Valid`）或日期/情绪标签非法
- `401 Unauthorized`：未携带有效 JWT 或设备凭证已撤销/无效
- `404 Not Found`：资源不存在（或不属于当前用户，防越权探测）
- `409 Conflict`：用户名已存在，或**同一 `(device_id, event_id)` 篡改内容重传**
- `503 Service Unavailable`：核心数据库不可用，或会话租约抢占/处理超时（附带 `Retry-After: 1`）

### 4. 统一 7 类情绪标签（规范化规则）
- 标准集合：`happy`、`sad`、`angry`、`neutral`、`fear`、`disgust`、`surprise`
- 兼容别名自动归一化：`calm` → `neutral`；`disgusted` → `disgust`（忽略大小写与前后空格）

---

## 二、阶段 1：基础底座、双认证、情绪上报与趋势统计

### 2.1 健康检查（无鉴权）
- **`GET /`** — 服务元信息
  - 响应 `200`：`{ "service": "iooi-emotion-egg", "version": "0.0.1-SNAPSHOT", "status": "running", "timestamp": "..." }`
- **`GET /healthz`** — 强弱依赖分级探活
  - 响应 `200`（正常）：`status = "ok"`（DB up + Redis up）
  - 响应 `200`（降级）：`status = "degraded"`（DB up + Redis down，不阻断主写入）
  - 响应 `503`（不可用）：`status = "unhealthy"`（DB down）

### 2.2 用户账号（无鉴权 / 用户 JWT）
- **`POST /user/register`**（无鉴权）— 用户注册
  - Request DTO：`{ "username": "alice", "email": "a@example.com", "password": "secret" }`（`username`、`password` 必填）
  - Response `200`：`{ "message": "Register success" }`；重复用户名返回 `409`
- **`POST /user/login`**（无鉴权）— 用户登录签发 JWT
  - Request DTO：`{ "username": "alice", "password": "secret" }`
  - Response `200`：`{ "token": "<jwt>" }`；账号或密码错误返回 `401`
- **`GET /log/user/profile`**（用户 JWT）— 获取个人资料
  - Response `200`：`{ "id": 1, "username": "alice", "email": "...", "signature": "...", "avatar": "...", "memory_paused": false }`
- **`PUT /log/user/profile`**（用户 JWT）— 更新签名与头像
  - Request DTO：`{ "signature": "今天也要开心", "avatar": "https://..." }`
  - Response `200`：`{ "message": "Profile updated" }`

### 2.3 设备管理（用户 JWT）
- **`POST /api/devices`** — 绑定新设备并签发一次性凭证
  - Request DTO：`{ "name": "卧室情绪蛋" }`（必填，最长 80 字符）
  - Response `201`（带响应头 `Cache-Control: no-store`）：
    ```json
    { "device_id": 1, "device_token": "egg_9f86d081..." }
    ```
    > 注意：`device_token` 明文**仅本次返回**，服务端只保存其 SHA-256 摘要。
- **`DELETE /api/devices/{id}`** — 撤销设备凭证
  - 强校验归属（`user_id` + `id`），设置 `revoked_at = NOW()`，此后该设备 Token 立刻失效。
  - Response `204 No Content`（不存在或非本人设备返回 `404`）
- **`GET /api/devices/{id}/status`** — 查看设备状态
  - Response `200`：`{ "online": false, "revoked": false }`

### 2.4 情绪事件幂等上报（设备 Bearer Token）
- **`POST /api/emotion/upload`** — 上报情绪交互事件
  - Request DTO（请求体限制 ≤ 128 KB）：
    ```json
    {
      "event_id": "evt-20261224-0001",
      "occurred_at": "2026-12-24T09:30:00+08:00",
      "text": "今天数学测验考了满分！",
      "emotion_label": "happy",
      "suggestion": "",
      "audio_path": "",
      "video_path": "",
      "network_state": "wifi"
    }
    ```
  - 幂等与冲突语义：
    - 首次上报 → 写入数据库并返回 `200`：`{ "id": 101, "duplicate": false }`
    - 断网重传（同 `device_id` + `event_id`，且内容完全一致）→ 返回原记录 `200`：`{ "id": 101, "duplicate": true }`
    - 篡改重传（同 `device_id` + `event_id`，但时间/文本/情绪标签等字段不同）→ 返回 `409 Conflict`

### 2.5 情绪明细查询与趋势众数统计（用户 JWT）
- **`GET /api/emotion/all?date=2026-12-24&page=1&page_size=50`** — 历史明细分页
  - `date` 可选（`YYYY-MM-DD`，按 `Asia/Shanghai` 当日 `[00:00, 次日 00:00)` 过滤）
  - `page` 默认 `1`（1~1000000），`page_size` 默认 `50`（1~100）
  - 排序：`occurred_at DESC, id DESC`
- **`GET /log/user/lastInteraction`** — 获取最近一条情绪交互（等价于分页第 1 条，无记录返回 `404`）
- **`GET /api/emotion-years`** — 获取用户有记录的年份列表（按 `Asia/Shanghai` 倒序，如 `[2026, 2025]`）
- **`GET /api/emotions/dominant`** — 情绪众数趋势统计
  - Query 参数：
    - 按年：`?filter=year&year=2026` → 按月分桶（`2026-01` ~ `2026-12`）
    - 按月：`?filter=month&year=2026&month=12` → 按月内周分桶（`Week 1` ~ `Week 6`）
    - 按周：`?filter=week&year=2026&month=12&week=4` → 按日期分桶（`2026-12-21` ~ `2026-12-27`，裁剪在当月内）
    - 按日：`?filter=day&year=2026&month=12&day=24` → 按小时分桶（`00:00` ~ `23:00`）
  - Response `200`：
    ```json
    {
      "data": {
        "2026-12": { "emotion_label": "happy" }
      }
    }
    ```

---

## 三、阶段 2~4：AI 陪伴对话、多智能体编排、长期记忆与异步日报

### 3.1 实时陪伴对话（设备 Bearer Token）
- **`POST /api/agent/turns`**（阶段 2 基础版 → 阶段 3 升级为 Graph 编排 → 阶段 4 支持 SSE 流式）
  - Request DTO：在 `Event` 基础上增加 `"session_key": "sess-001"`（必填，最长 80 字符）
  - 执行约束：**先落库事件 → 抢占会话租约（释放 DB 连接）→ 执行 Multi-Agent / Tool Calling → 凭租约版本号 fencing 回写结果**
  - Response `200`：
    ```json
    {
      "run_id": 12,
      "session_id": 3,
      "interaction_id": 101,
      "status": "completed",
      "reason": "",
      "steps": 2,
      "reply": "太棒了！考满分一定付出了很多努力吧～",
      "persona": "cheerful_egg",
      "tone": "warm",
      "asset_id": "anim_happy_jump",
      "tools": [
        { "name": "query_recent_emotions", "status": "ok", "duration_ms": 18 }
      ],
      "created_at": "2026-12-24T09:30:02+08:00"
    }
    ```
    > 若安全护栏触发或模型超时/格式非法，返回降级结果：`status = "degraded"`、`reason = "timeout" / "safety_guard" / ...`，并保证 `asset_id` 落在白名单内。
- **`GET /api/agent/runs/{id}`**（用户 JWT）— 查询某次 Agent 运行审计记录与工具调用耗时

### 3.2 长期记忆管理与语义检索（用户 JWT，Stage 4 已接入 `pgvector` HNSW + 后台异步提炼）
- **`GET /api/agent/memories`** — 查看未过期的长期记忆列表（按时间倒序，最多 100 条）
- **`GET /api/agent/memories/search?q={query}&topK={5}`** — 基于 `pgvector` 余弦相似度语义检索当前用户的长期记忆，返回 `[{ id, memory_type, content, similarity, strategy }]`
- **`POST /api/agent/memories`** — 手动写入一条记忆（`{ "interaction_id": 101, "memory_type": "preference", "content": "喜欢打羽毛球" }`），自动计算并落库 512 维向量 → `201 Created`
- **`POST /api/agent/memories/reindex`** — 为尚未生成向量的历史有效记忆执行增量向量回填 → `200 OK`
- **`DELETE /api/agent/memories/{id}`** — 删除（遗忘）指定记忆（强校验归属）→ `204 No Content`
- **`GET /api/agent/memory-preference`** — 查询隐私开关状态、当前向量网关与已向量化记忆覆盖率
- **`PUT /api/agent/memory-preference`** — 开启/暂停自动记忆与对话记忆注入（`{ "paused": true }`）→ `204 No Content`

### 3.3 多小人 SSE 接力讨论与全链路语音交互（Stage 3/4）

#### 核心协作时序图（语音/文本 → 长期记忆语义唤醒 → 多小人接力 + 防复读 → Barge-In 打断 → 异步提炼）

```mermaid
sequenceDiagram
    autonumber
    participant Edge as 树莓派 / 网页剧场
    participant Sec as Spring Security<br/>(ROLE_DEVICE)
    participant Disc as DiscussionService<br/>(多小人编排引擎)
    participant Mem as AgentMemoryService<br/>(pgvector HNSW)
    participant Py as Python AI 微服务<br/>(:18090)
    participant LLM as DeepSeek LLM<br/>(JSON_OBJECT Mode)
    participant Ext as MemoryExtractionService<br/>(后台守护线程)

    Edge->>Sec: POST /api/agent/voice/stream (Bearer egg_... + 短录音)
    Sec->>Disc: 校验设备凭证通过 (ROLE_DEVICE)
    Disc->>Py: POST /asr (X-Trace-Id)
    Py-->>Disc: SenseVoice-Small (CPU): 文本 + 7类声学情绪
    Disc-->>Edge: SSE event: asr_result

    Disc->>Disc: 幂等落库情绪事件 + 抢占新 Epoch (中止旧流)
    Disc-->>Edge: SSE event: session_started (epoch, planned_speakers)

    Disc->>Mem: recallForDialogue(userId, userText, topK=5)
    Mem->>Py: POST /embed (mode=query, bge-small-zh-v1.5 CPU)
    Py-->>Mem: 512维归一化向量 (~20ms)
    Mem-->>Disc: pgvector 余弦 Top-K + 近期兜底记忆
    Disc-->>Edge: SSE event: memories_recalled

    loop 逐位小人接力 (1..max_speakers，默认 2~3 位)
        Disc->>Disc: 检查 Epoch 是否被用户新插话抢占 (Barge-In)
        Disc->>LLM: 拼装共享底座 + 专属人设 + 记忆 + 前序台词 (+ 可选只读工具)
        LLM-->>Disc: 结构化 JSON {reply, persona, tone, asset_id}
        opt 第 2/3 棒命中 2-gram 防复读硬锁
            Disc->>LLM: 升温 + 强对比纠偏重生成 1 次
            LLM-->>Disc: 差异化视角台词
        end
        Disc-->>Edge: SSE event: speaker_turn (台词/灯色/白名单动画)
        Disc->>Py: POST /tts (CosyVoice2 .spk.pt 缓存 + 动态情绪指令)
        Py-->>Disc: WAV 音频 (异常自动兜底 Edge-TTS)
        Disc-->>Edge: SSE event: speaker_audio (Base64 音频)
    end

    alt 中途被用户新插话抢占 (更高 Epoch)
        Disc-->>Edge: SSE event: discussion_interrupted (仅落库已听到的发言)
    else 正常说完交回话筒
        Disc->>Disc: Fencing Token 原子提交 run / messages / tool_calls
        Disc-->>Edge: SSE event: discussion_done (run_id, tools 审计)
        Disc--)Ext: extractAsync(userText, emotion, reply) [异步不阻塞]
        Ext->>LLM: 外置 memory-extractor.txt 提炼偏好/情景事实
        Ext->>Py: POST /embed (mode=document)
        Ext->>Mem: 余弦相似度 >= 0.86 合并刷新 / 否则新增落库
    end
```

- **`POST /api/agent/discussions/stream`**（设备 Bearer Token，`Accept: text/event-stream`）
  - Request DTO：`{ "session_key": "sess-1", "event_id": "disc-...", "occurred_at": "...", "text": "...", "emotion_label": "fear", "preferred_speaker": null, "max_speakers": 2, "interrupted_epoch": null, "network_state": "wifi", "enable_tts": true }`
  - 支持多情绪小人逐条接力讨论、Barge-In 抢占打断（`interrupted_epoch`）与可选逐条语音合成（`enable_tts: true`）。
  - SSE 事件流顺序：`session_started` → `memories_recalled`（命中语义记忆时）→ 多次 `speaker_turn` + `speaker_audio` → `discussion_done`（或被抢占时 `discussion_interrupted`）。
- **`POST /api/agent/voice/stream`**（设备 Bearer Token，`multipart/form-data`，字段：`file`、`session_key`、`max_speakers`、`preferred_speaker`、`interrupted_epoch`）
  - 接收树莓派或浏览器上传短音频 → 本地 `SenseVoice-Small` 转写文字并识别 7 类声学情绪（第一时间推送 `asr_result`）→ 自动接力多小人讨论与专属音色下发。
- **`POST /api/agent/tts`**（`ROLE_USER` 或 `ROLE_DEVICE`）— 单句语音合成试听（返回音频流及 `X-Speech-Engine` 响应头）。

#### 配网双认证与幂等上报 / 异步日报 Outbox 时序图

```mermaid
sequenceDiagram
    autonumber
    participant App as App / 网页管理端
    participant Pi as 树莓派硬件
    participant API as Java 核心后端 (:18080)
    participant PG as PostgreSQL (pgvector)

    App->>API: POST /user/login (账号密码)
    API-->>App: 200 OK { token: JWT (ROLE_USER) }
    App->>API: POST /api/devices (Bearer JWT)
    API->>PG: 生成随机 egg_... Token，仅存 SHA-256 摘要
    API-->>App: 201 Created (Cache-Control: no-store) { device_id, device_token }
    App-->>Pi: 离线配网写入 ~/.iooi_egg_state.json (chmod 0600)

    Pi->>API: POST /api/emotion/upload (Bearer egg_..., event_id="evt-1")
    API->>PG: 同事务: INSERT ON CONFLICT DO NOTHING + daily_reports version++
    API-->>Pi: 200 OK { id: 101, duplicate: false }

    Note over Pi,API: 弱网超时重传同 event_id
    Pi->>API: POST /api/emotion/upload (event_id="evt-1", 内容相同)
    API-->>Pi: 200 OK { id: 101, duplicate: true } (内容被篡改则返回 409 Conflict)
```

### 3.4 角色花名册热更新与声纹库管理（用户 JWT，Stage 3）
- **`GET /api/agent/roster`**（公开只读）— 获取当前生效角色列表（灯色、动画、温度、音色）
- **`GET/PUT /api/agent/roster/admin`**、**`POST /api/agent/roster/roles`**、**`PUT/DELETE /api/agent/roster/roles/{id}`** — 在线热更新角色花名册、Prompt 与剧场规则（实时落盘 `data/agents/`）
- **`GET/POST /api/voice-profiles`**、**`PATCH/DELETE /api/voice-profiles/{id}`**、**`POST /api/voice-profiles/{id}/preview`**、**`GET /api/voice-profiles/{id}/audio`** — 自定义 5 秒声纹采集入库、预提取 `.spk.pt` 特征向量、原声回放与情绪试听。

### 3.5 异步日报与故障重放（用户 JWT，Stage 2）
- **`GET /api/reports/{date}`** — 查询指定日期（`YYYY-MM-DD`）的情绪日报状态（`pending / ready / failed`）与各情绪计数
- **`POST /api/reports/{date}/retry`** — 失败日报手动重新入队 → `202 Accepted`

---

## 四、内部微服务契约：Java 后端 ↔ Python 本地 AI 服务（`:18090`）

> 本地 Python 服务默认仅监听回环地址 `http://127.0.0.1:18090`，由 Java 后端通过 `HttpSpeechServiceGateway` 与 `HttpEmbeddingGateway` 内部调用，所有请求透传 `X-Trace-Id` 实现 `logs/iooi-app.log` 与 `logs/iooi-voice.log` 双向排障关联。

| 端点 | 方法 | 用途 | 请求体 / 关键响应 |
| :--- | :--- | :--- | :--- |
| **`/health`** | `GET` | 探活与本地模型加载状态 | 返回 `cosyvoice_local_loaded`、`sensevoice_loaded`、`embedding_loaded`、`voice_prompts_file` |
| **`/asr`** | `POST` | 语音转文字 + 7 类声学情绪识别 | `multipart/form-data` (`file`) → `{ "text", "emotion_label", "confidence", "engine", "trace_id" }` |
| **`/tts`** | `POST` | 5 秒音色克隆 + 动态情绪指令合成 | JSON `{ "text", "voice_id", "speed", "pitch", "emotion", "tone", "reference_audio_path" }` → 二进制 `audio/wav` 或 `audio/mpeg` + 响应头 `X-Speech-Engine` |
| **`/voiceprint/extract`** | `POST` | 预提取 `.spk.pt` 持久化声纹缓存 | JSON `{ "reference_audio_path" }` → `{ "voiceprint_path", "cache_status", "cost_ms", "trace_id" }` |
| **`/embed`** | `POST` | 本地 CPU 中文文本向量化（512 维） | JSON `{ "texts": ["..."], "mode": "document" \| "query" }` → `{ "embeddings": [[...]], "dimension": 512, "model", "device", "cost_ms", "trace_id" }` |

---

## 五、暂缓/可选接口（按需后期补充）
原 Go 项目中还包含社区发帖（`POST /log/community/post`、`GET /log/community/posts`）与设备 WebSocket（`GET /api/device/ws`），为了聚焦求职王牌核心（后端硬核工程 + Multi-Agent），优先把上述主链路打穿，有余力时再按需补齐。

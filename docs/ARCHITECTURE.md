# IOOI 情绪蛋 · 系统架构与核心设计文档（ARCHITECTURE）

> 本文档面向团队协作者、硬件端对接同学及技术评审，全面拆解 **Java 业务核心后端**、**Python 本地 AI 推理微服务**、**树莓派边缘 HAL** 三大子系统的模块职责、核心数据流与关键架构决策（ADR）。

---

## 一、双服务分层全景与模块依赖

IOOI 情绪蛋采用 **Java 核心业务编排 + Python 本地 AI 推理微服务的双进程解耦架构**，通过 HTTP + `X-Trace-Id` 关联日志完成跨语言协同：

```mermaid
flowchart TB
    subgraph EdgeLayer["1. 边缘硬件与前端交互层"]
        PI["树莓派客户端 egg_client.py<br/>hardware_hal.py (LED/LCD/Mic/Spk)"]
        FE["独立业务 Web 前端 (emotional_egg)<br/>Tailwind CSS 4: 登录/趋势看板/个人中心"]
        UI_PLAY["内置剧场页 agent-playground.html<br/>SSE 讨论流 + 音频队列 + 记忆面板"]
        UI_ADMIN["内置创作台 agent-admin.html<br/>角色工坊 / 声纹实验室 / 剧场规则"]
    end

    subgraph JavaCore["2. Java Spring Boot 4.2.1 业务核心 (:18080)"]
        COMMON["common<br/>双认证 SecurityFilterChain<br/>128KB 护栏 / 全局异常 / CORS"]
        USER["user<br/>注册 / 登录 / JWT / 资料"]
        DEVICE["device<br/>设备绑定 / SHA-256 Token / 撤销"]
        EMOTION["emotion<br/>ON CONFLICT 幂等上报<br/>7类归一化 / 东八区众数趋势"]
        REPORT["report<br/>合并型异步日报 Outbox 状态机"]

        subgraph AgentDomain["agent 核心智能体域"]
            CTRL["controller<br/>Turns / Discussions / Voice<br/>Memories / Roster / VoiceProfiles"]
            COUNCIL["council<br/>SpeakerRouter / DiscussionService<br/>DiscussionGuardrails / EpochRegistry<br/>AgentRosterLoader"]
            SVC["service<br/>AgentTurnService / LeaseManager<br/>AgentMemoryService / MemoryExtractionService<br/>AgentReadOnlyTools / SafetyGuard / VoiceProfileService"]
            GW_LLM["llm<br/>LlmGateway / SpringAiChatLlmGateway<br/>StubLlmGateway / HardwareAssetWhitelist"]
            GW_EMB["embedding<br/>EmbeddingGateway / Http / OpenAI / Stub<br/>VectorLiteralCodec"]
            GW_SP["speech<br/>SpeechGateway / Http / Stub"]
        end
    end

    subgraph PyAI["3. Python FastAPI 本地 AI 微服务 (:18090)"]
        PY_ROUTES["routes.py & server.py<br/>/asr /tts /embed /voiceprint/extract /health"]
        PY_CFG["config.py & voice_prompts.json<br/>零盘符 models/ + mtime 热更新配置"]
        PY_ASR["asr_engine.py<br/>SenseVoice-Small (CPU 0显存)"]
        PY_TTS["tts_engine.py<br/>CosyVoice2-0.5B (GPU FP16 单例+串行锁)<br/>三级 .spk.pt 缓存 + Edge-TTS 兜底"]
        PY_EMB["embedding_engine.py<br/>BAAI/bge-small-zh-v1.5 (CPU 512维)"]
        PY_AUD["audio_utils.py<br/>ffmpeg 16kHz 单声道转码与缓存"]
    end

    subgraph Infra["4. 数据与外部能力层"]
        PG[("PostgreSQL 16 + pgvector<br/>Flyway V1~V4 + HNSW 向量索引")]
        REDIS[("Redis 7")]
        DEEPSEEK["DeepSeek / OpenAI 兼容 API<br/>(强制 JSON_OBJECT 模式)"]
    end

    PI --> COMMON
    FE --> COMMON
    UI_PLAY --> COMMON
    UI_ADMIN --> COMMON

    COMMON --> USER
    COMMON --> DEVICE
    COMMON --> EMOTION
    COMMON --> REPORT
    COMMON --> CTRL

    CTRL --> COUNCIL
    CTRL --> SVC
    COUNCIL --> SVC
    COUNCIL --> GW_LLM
    COUNCIL --> GW_SP
    SVC --> GW_LLM
    SVC --> GW_EMB
    SVC --> GW_SP
    SVC --> EMOTION

    USER --> PG
    DEVICE --> PG
    EMOTION --> PG
    REPORT --> PG
    REPORT --> REDIS
    SVC --> PG
    COUNCIL --> PG

    GW_LLM --> DEEPSEEK
    GW_EMB --> PY_ROUTES
    GW_SP --> PY_ROUTES

    PY_ROUTES --> PY_ASR
    PY_ROUTES --> PY_TTS
    PY_ROUTES --> PY_EMB
    PY_ASR --> PY_AUD
    PY_TTS --> PY_AUD
    PY_ASR --> PY_CFG
    PY_TTS --> PY_CFG
    PY_EMB --> PY_CFG
```

---

## 二、Java 后端模块全景拆解（`com.iooi.*`）

### 2.1 六大顶级业务模块

| 模块包名 | 核心类 | 职责与边界 | 关键工程保障 |
| :--- | :--- | :--- | :--- |
| **`common`** | `SecurityConfig`, `JwtService`, `JwtAuthenticationFilter`, `DeviceAuthenticationFilter`, `GlobalExceptionHandler` | 双认证安全边界、128KB 请求体前置拦截、CORS、统一 `ApiError` JSON 输出 | 过滤器不注册为 `@Component` 避免重复执行；放行 `DispatcherType.ASYNC` 防止 SSE 结束报 Access Denied |
| **`user`** | `UserController`, `UserService`, `UserEntity`, `UserRepository` | 用户注册、BCrypt 登录签发 HS256 JWT、资料与 `memory_paused` 隐私总开关 | 密码强加盐哈希，用户名唯一冲突返 `409` |
| **`device`** | `DeviceController`, `DeviceService`, `DeviceTokenService`, `DeviceEntity` | 树莓派设备绑定、32 字节随机 `egg_` Token 签发、SHA-256 摘要入库、即时撤销 | 明文凭证带 `Cache-Control: no-store` 仅返回一次；撤销后 `revoked_at IS NOT NULL` 秒级失效 |
| **`emotion`** | `EmotionController`, `EmotionService`, `EmotionInteractionRepositoryImpl`, `EmotionTrendAggregator`, `EmotionLabelNormalizer` | 设备情绪事件幂等上报、7 类情绪标签归一化、按年/月/周/日东八区众数趋势聚合 | 原生 `INSERT ... ON CONFLICT DO NOTHING` 规避 PG `25P02` 事务中止；同 `event_id` 篡改内容返 `409` |
| **`report`** | `DailyReportController`, `DailyReportService`, `DailyReportEntity` | 每日情绪统计与合并型异步 Outbox 状态机（`pending / ready / failed`） | 同日多次写入仅递增 `version` 合并为一次聚合；Redis 宕机后扫 PostgreSQL 部分索引自动追平 |
| **`agent`** | 见下方 6 个子模块拆解 | 单轮陪伴、多小人圆桌讨论、语音交互、长期记忆、只读工具与声纹资产库 | 核心复杂域，严格按 **编排 / 领域服务 / 外部能力端口** 分层 |

### 2.2 `agent` 核心域六大子模块详解

1. **`agent.council`（多小人协作编排内核 — 项目核心特色）**
   - `AgentRosterLoader`：启动时从 classpath 种子复制并加载 `data/agents/roster.yml` 与 `personas/*.txt`，支持运行时 CRUD 与零重启热更新。
   - `SpeakerRouter`：按「用户显式点名/台词别名命中 → 当前情绪主责角色 → `followup_ids` 差异化立场接力」动态编排 1~3 位上场顺序（后端硬锁上限 `<= 3`）。
   - `DiscussionService`：SSE 逐条接力主管道；前一位说完立刻推 `speaker_turn` + `speaker_audio` 给前端/树莓派，后一位看见前一位台词后自然接话或温和反驳。
   - `DiscussionGuardrails`：程序级确定性硬锁——2-gram 相似度 + 常见顺从复读短语检测（防“左脚踩右脚”复读机），命中时自动升温并追加强对比纠偏提示重试一次；同时强制裁剪口语播报长度。
   - `DiscussionEpochRegistry`：内存 + DB 租约版本号双层 Epoch 抢占注册表，实现 **Barge-In 随时插话秒打断**。

2. **`agent.service`（租约、记忆、提炼、工具与声纹领域服务）**
   - `AgentSessionLeaseManager`：无长事务并发控制，提供 `acquireLease` / `preemptEpoch` 与 `commitRunWithFencing` / `commitDiscussionWithFencing`，凭单调递增 `lease_version` 防止超时慢请求覆写新状态。
   - `SafetyGuard`：毫秒级前置高风险词护栏，命中直接短路返回专业安抚与安全动画，不调外部大模型、不写长期记忆。
   - `AgentMemoryService`：负责长期记忆 CRUD、`pgvector` 混合语义召回（`recallForDialogue` / `searchActiveMemories`）、语义相似度去重合并（`upsertExtractedMemory`）、增量向量回填（`reindexMissingEmbeddings`）与每小时定时清理过期情景记忆（`@Scheduled`）。
   - `MemoryExtractionService`：独立 2 线程守护池，对话完成后异步读取外置 `prompts/memory-extractor.txt` 提炼 0~2 条 `preference` / `episodic` 记忆；内置手机号/身份证/密码正则拒存护栏，离线 Stub 模式自动降级轻量规则提炼。
   - `AgentReadOnlyTools`：每轮对话独立实例化并由后端闭包强绑定 `userId`（杜绝 Prompt 注入跨用户越权），暴露 `query_recent_emotions` 与支持语义检索参数的 `query_user_memories(query)`，仅落库脱敏审计指标（工具名/状态/耗时）。
   - `VoiceProfileService`：管理 `voice_profiles` 声纹库（上传干声、触发预提取 `.spk.pt`、重命名、跨角色绑定、情绪试听）。

3. **`agent.llm` / `agent.embedding` / `agent.speech`（六边形端口-适配器层）**
   - **`LlmGateway`**：隔离 Spring AI `ChatClient`，支持 `SpringAiChatLlmGateway`（DeepSeek / 任意 OpenAI 兼容服务，开启 `response-format: JSON_OBJECT` 与 Markdown 围栏清洗）与 `StubLlmGateway`；配套 `HardwareAssetWhitelist` 拦截模型幻觉动画编号。
   - **`EmbeddingGateway`**：隔离文本向量化协议，默认 `HttpEmbeddingGateway` 调本地 Python `/embed`，支持零改代码切换 `OpenAiCompatibleEmbeddingGateway`（硅基流动/百炼/OpenAI）或 `StubEmbeddingGateway`（确定性 512 维特征哈希）。
   - **`SpeechGateway`**：隔离语音识别与合成协议，`HttpSpeechServiceGateway` 透传 `X-Trace-Id` 对接 Python 微服务，TTS 故障温和降级不影响文字与动画主链路。

---

## 三、Multi-Agent《头脑特工队》多小人协作编排机制

> 📘 完整专题拆解（含为何非单次 Prompt 扮演、双层前后台 Agent 拓扑与工具分工工程规范）详见 [docs/MULTI_AGENT_DESIGN.md](MULTI_AGENT_DESIGN.md)。

多智能体系统最容易踩三个坑：**无意义复读（左脚踩右脚）、多轮延迟卡顿、用户插话后记忆错乱**。`DiscussionService` 通过以下四重机制解决：

```mermaid
stateDiagram-v2
    [*] --> PreemptEpoch: 收到讨论/语音请求
    PreemptEpoch --> SafetyAndQuota: 幂等落库事件 + 递增 Epoch 抢占旧流
    SafetyAndQuota --> DegradedShortCircuit: 命中高风险词 / 超日限额
    SafetyAndQuota --> SemanticRecall: 通过校验

    SemanticRecall --> SpeakerLoop: pgvector 语义召回 Top-K + 推送 memories_recalled

    state SpeakerLoop {
        [*] --> CheckPreempt: 检查 Epoch 与连接状态
        CheckPreempt --> GenerateTurn: 当前仍为最新 Epoch
        CheckPreempt --> Interrupted: 已被更高 Epoch 抢占
        GenerateTurn --> AntiRepeatCheck: 第 2/3 棒执行 2-gram 防复读检测
        AntiRepeatCheck --> RetryContrast: 命中复读 -> 升温 + 强纠偏重试 1 次
        AntiRepeatCheck --> EmitTurnAndTts: 通过 -> 推 speaker_turn + speaker_audio
        RetryContrast --> EmitTurnAndTts
        EmitTurnAndTts --> CheckPreempt: 下一位小人看见前文继续接力
    }

    SpeakerLoop --> CommitPartial: 中途打断 (仅落库用户已听到的发言)
    SpeakerLoop --> CommitFull: 全部说完 -> Fencing Token 原子提交
    CommitFull --> AsyncMemoryExtract: 后台守护线程异步提炼记忆 + 语义去重
    CommitPartial --> [*]
    DegradedShortCircuit --> [*]
    AsyncMemoryExtract --> [*]
```

1. **Prompt 前缀缓存友好**：`buildRoleSystemPrompt` 刻意把全体小人共享的固定底座规则（`base-rules.txt`）放在最前面，再拼装角色人设、接力指令与召回记忆，最大化命中 DeepSeek 自动 Prompt Prefix Cache 降低首字延迟与费用。
2. **只读工具按需挂载**：仅当用户话语触发历史关键词（`最近/这周/上次/记得/历史/趋势...`）时才向第 1 位主责小人挂载 `AgentReadOnlyTools`，日常闲聊零工具 Token 开销。
3. **Barge-In 防记忆污染**：当第 1 位小人刚说完、第 2 位还在生成时用户插话打断，新请求推进 `epoch`。旧流在生成完毕写入前二次校验 `epochRegistry.isCurrent(...)`，立即丢弃未说出口的台词，仅把用户**确实已听到**的部分追加`（讨论被用户插话继续）`存入对话历史，保证下一轮话题无缝衔接。

### 3.1 为何是真正的 Multi-Agent 编排而非“单次 Prompt 角色扮演”？

本系统遵循工程界高可控性的 **Orchestrator-Workers（有界编排器 + 多角色执行体）** 范式，与“单次调大模型一口气演完 3 个角色剧本”存在本质差异：
1. **多次独立 Agent 推理循环**：每轮按 `lineup` 依次执行 N 次独立调用，后一位 Agent 把前一位真实吐出的台词作为最新环境观测输入，实现真正的“听完接话 / 温和反驳”；
2. **五维运行态隔离**：每个角色不仅人设独立，还各自拥有独立采样温度（如怕怕 `0.45` 严谨 vs 乐乐 `0.85` 活泼）、差异化工具挂载权限（仅主责 Agent 按需挂载只读历史工具，防止多 Agent 重复查库）、以及独立的物理执行器绑定（LED 颜色 + 白名单动画 + 专属 `.spk.pt` 声纹）；
3. **显式协调与可中断性**：协调器在 Agent 之间插入确定性 2-gram 防复读硬锁与 Barge-In Epoch 取消边界——单次剧本生成无法中途打断，而分步接力可在第 1 棒说完后即时中止剩余 Agent，做到零 Token 浪费；
4. **前后台职责解耦**：前台情绪小人专注低延迟口语陪伴，后台独立的 `MemoryExtractionService` Agent 以独立 Prompt 模板和低温（`0.2`）异步执行结构化事实提炼与语义去重；
5. **平滑演进能力**：架构上已为异构模型路由（按角色配置不同 `model`）与角色专属工具分工预留扩展点。

---

## 四、Python 本地 AI 推理微服务架构（`scripts/voice_service/`）

为在消费级笔记本 **NVIDIA RTX 3060 Laptop 6GB** 上同时稳跑 **ASR + 声学情绪 + 5 秒音色克隆 + 512 维中文文本向量**，服务做了精细的模块拆分与显存隔离：

| 模块文件 | 运行设备 | 显存占用 | 核心职责与优化设计 |
| :--- | :--- | :--- | :--- |
| **`asr_engine.py`** | CPU (`SenseVoice-Small`) | **0 MB** | 单次前向同时输出转写文字 + 7 类声学情绪标签（~70ms/句），通过外置 `voice_prompts.json` 映射标签 |
| **`embedding_engine.py`** | CPU (`bge-small-zh-v1.5`) | **0 MB** | 复用 `transformers + torch`（零额外依赖），按 BGE 官方协议执行 CLS Pooling + L2 归一化，查询仅 ~20ms |
| **`tts_engine.py`** | GPU FP16 (`CosyVoice2-0.5B`) | **常驻 2.4 GB / 峰值 3.4 GB** | 全局单例 + `asyncio.Semaphore(1)` 串行锁防并发爆显存；初始化强制 ONNX 分词器走 CPU 释放 ~1.8 GB 显存；声纹特征三级缓存（CPU 内存 → `.spk.pt` 磁盘 → 首次提取）；异常自动回落免费 Edge-TTS |
| **`audio_utils.py`** | CPU (`ffmpeg`) | **0 MB** | 统一转码浏览器 `webm/opus` 与硬件音频为 16kHz 单声道 PCM WAV，按 mtime 缓存并截断至配置秒数 |
| **`config.py` + `voice_prompts.json`** | - | - | 自动读取根目录 `.env`、相对路径 `models/`、双端对齐日志 `logs/iooi-voice.log`，并对 JSON 配置做微秒级 `mtime` 免重启热更新 |

---

## 五、树莓派边缘端硬件抽象架构（`scripts/pi_simulator/`）

由于硬件外设选型（灯环型号、屏幕驱动、麦克风声卡）易变，客户端采用 **协议层与硬件层分离**：
- **`egg_client.py`（纯标准库协议层）**：管理配网凭证持久化（Linux 自动 `chmod 0600`）、多段表单录音上传、SSE 流式帧解析与 Barge-In 打断信号协调。
- **`hardware_hal.py`（硬件抽象层 `EggHardwareAdapter`）**：统一收敛为 `set_led_color`、`play_animation`、`enqueue_audio`、`stop_audio_immediately`、`record_voice_clip` 五个契约方法。软件联调期默认运行 `SimulatedEggHardware`，真机联调期硬件同学直接填充 `RaspberryPiHardwareSkeleton` 即可。

---

## 六、关键架构决策记录（ADR）

### ADR-001：为何拆分 Java 业务核心 + Python AI 微服务，而非纯 Java 或纯 Python？
- **决策**：业务状态机、并发安全、双认证、持久化与编排由 **Spring Boot 4 (Java 17)** 承载；本地深度学习推理（PyTorch / FunASR / CosyVoice / Transformers）独立封装为 **FastAPI (Python 3.10)** 微服务，通过本地 HTTP + `X-Trace-Id` 通信。
- **权衡**：避免 Java 强行 JNI 绑定 PyTorch 的环境地狱，同时发挥 Java 在事务边界、类型安全、强鉴权与工程可维护性上的优势；后续 AI 推理节点可零改代码平滑迁移至独立 GPU 服务器。

### ADR-002：为何采用“先落库 + 会话租约 Fencing Token”，严禁在 `@Transactional` 中调用大模型？
- **决策**：`AgentTurnService` 与 `DiscussionService` 顶层不加 `@Transactional`，拆为「短事务落库并抢占租约 → 无事务区调 LLM/TTS → 短事务凭 `lease_version` 校验回写」。
- **权衡**：一次多小人讨论 + TTS 耗时可达 10~30 秒，若持有 DB 事务连接，几十并发就会瞬间打满 HikariCP 连接池引发雪崩；`lease_version` 单调递增从根源防止超时旧请求覆盖新对话。

### ADR-003：为何采用 `ROLE_USER` JWT 与 `ROLE_DEVICE` SHA-256 Token 双认证隔离？
- **决策**：App/网页端使用短期无状态 HS256 JWT，树莓派硬件端使用高熵随机 `egg_` Token（库仅存 SHA-256，支持单设备随时撤销），Spring Security 按路径严格校验角色。
- **权衡**：硬件部署在物理环境存在被拔卡提取凭证风险；双认证确保即使设备凭证泄露，攻击者既无法越权读取用户历史/修改记忆（返 `403`），用户也能一键吊销该设备（返 `401`），且拖库无法反推明文。

### ADR-004：为何选用 PostgreSQL `pgvector` + HNSW + 本地 CPU `bge-small-zh-v1.5`？
- **决策**：直接将现有 PostgreSQL 16 升级为 `pgvector/pgvector:pg16`，给 `agent_memories` 追加 `vector(512)` 与 HNSW 余弦索引，通过原生 SQL `CAST(:vec AS vector)` 查询，由本地 Python `/embed` 跑 CPU 轻量模型。
- **权衡**：
  1. 避免引入独立向量库（Milvus/Qdrant）带来的双写一致性与运维负担，一条 SQL 同时完成 `user_id` 权限隔离、过期时间过滤与余弦 Top-K 排序；
  2. HNSW 相比 IVFFlat 无需预先训练聚类中心，从第 1 条记忆到数万条记忆都保持高召回率；
  3. 绕开 Hibernate 7 自定义向量方言兼容风险，同时 DeepSeek 官方无 Embedding API，本地 CPU 模型零费用且零显存竞争。

### ADR-005：为何所有外部 AI 能力均封装为 Hexagonal Gateway 端口？
- **决策**：`LlmGateway`、`SpeechGateway`、`EmbeddingGateway` 均面向接口编程，并提供离线 `Stub` 实现。
- **权衡**：隔离上游厂商协议变更（DeepSeek → 通义/硅基流动/Ollama 仅改 `.env`），并保障无 API Key、无 GPU 环境下 103 条自动化测试与 CI 流水线 100% 离线可跑。

### ADR-006：为何将角色花名册、Prompt 模板与语音情绪映射全部外置化与热更新？
- **决策**：角色配置落盘 `data/agents/`、提炼规则外置 `prompts/memory-extractor.txt`、语音情绪指令外置 `voice_prompts.json` 并按 `mtime` 自动重载。
- **权衡**：业务迭代与二次开发（例如把“头脑特工队”换成“学习督促团”或“历史人物辩论”）无需重新编译发版，也不必重启耗时的本地 GPU 大模型。

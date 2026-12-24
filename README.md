# 🥚 IOOI 情绪蛋 · Multi-Agent 边云协同智能陪伴平台（Java 后端版）

[![Java](https://img.shields.io/badge/Java-17-orange.svg)](#技术栈)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.1-6DB33F.svg)](#技术栈)
[![Spring AI](https://img.shields.io/badge/Spring%20AI-2.1.1-blue.svg)](#技术栈)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16%20%2B%20pgvector-336791.svg)](#技术栈)
[![Tests](https://img.shields.io/badge/Tests-103%20Passing-brightgreen.svg)](#测试与质量保障)

> 面向树莓派边缘硬件与桌面剧场的**《头脑特工队》式多情绪小人实时语音陪伴系统**。  
> 以**生产级后端工程规范**（双认证隔离、无长事务租约、合并型异步 Outbox、pgvector 语义长期记忆、全本地语音克隆与向量推理、零硬编码热更新）为核心设计目标。

---

## 1. 系统整体架构

```mermaid
flowchart LR
    subgraph Edge["边缘终端 / 前端交互层"]
        PI["树莓派客户端<br/>scripts/pi_simulator/egg_client.py<br/>HAL: LED / LCD / Mic / Speaker"]
        FE["独立业务前端 (队友仓库 emotional_egg)<br/>Tailwind CSS 4 多页应用<br/>登录 / 情绪趋势看板 / 个人资料"]
        WEB["内置 AI 调试控制台 (:18080)<br/>agent-playground.html (剧场/记忆)<br/>agent-admin.html (角色/声纹库)"]
    end

    subgraph Backend["Spring Boot 4.2.1 核心业务后端 (:18080)"]
        SEC["Spring Security 7 双认证链<br/>ROLE_USER JWT | ROLE_DEVICE SHA-256"]
        COUNCIL["多小人 SSE 接力编排引擎<br/>DiscussionService + Barge-In Epoch<br/>防复读硬锁 + 安全护栏 + 硬件白名单"]
        MEM["长期记忆与异步提炼引擎<br/>AgentMemoryService + MemoryExtractionService<br/>只读 Tool Calling 隐私审计"]
        REPORT["合并型异步日报 Outbox<br/>DailyReportService"]
        GW["端口-适配器抽象层<br/>LlmGateway | SpeechGateway | EmbeddingGateway"]
    end

    subgraph Data["数据与缓存底座 (Docker)"]
        PG[("PostgreSQL 16 + pgvector<br/>(:15432)<br/>Flyway V1~V4 + HNSW 向量索引")]
        REDIS[("Redis 7<br/>(:26379)")]
    end

    subgraph AI["AI 推理能力"]
        LLM["DeepSeek / OpenAI 兼容 API<br/>Spring AI 2.1.1 (JSON Mode)"]
        PY["本地 Python AI 微服务 (:18090)<br/>ASR: SenseVoice-Small (CPU)<br/>TTS: CosyVoice2-0.5B (GPU FP16)<br/>Embed: bge-small-zh-v1.5 (CPU)"]
    end

    PI -->|"Bearer egg_... / SSE"| SEC
    FE -->|"JWT / CORS"| SEC
    WEB -->|"JWT / Bearer egg_..."| SEC
    SEC --> COUNCIL
    SEC --> MEM
    SEC --> REPORT
    COUNCIL --> MEM
    COUNCIL --> GW
    MEM --> GW
    COUNCIL --> PG
    MEM --> PG
    REPORT --> PG
    REPORT --> REDIS
    GW -->|"HTTPS"| LLM
    GW -->|"HTTP + X-Trace-Id"| PY
```

---

## 2. 核心特性与工程亮点

| 维度 | 核心能力与工程实现 |
| :--- | :--- |
| **安全与双认证隔离** | `ROLE_USER`（HS256 JWT）与 `ROLE_DEVICE`（一次性明文下发、库存 SHA-256、可即时撤销）严格路由隔离；128KB 请求体前置拦截护栏。 |
| **高并发幂等与无长事务** | 情绪上报基于 `(device_id, event_id)` 唯一键与 `INSERT ... ON CONFLICT DO NOTHING` 实现并发幂等；大模型推理通过 `agent_sessions` 租约 + 单调递增 `lease_version`（Fencing Token）彻底脱离数据库长事务。 |
| **多小人 SSE 接力与 Barge-In** | 支持 2~3 位不同人设/温度的小人逐条 SSE 接力讨论；内置 2-gram 防“左脚踩右脚”复读纠偏硬锁；用户随时插话自动推进会话 `epoch` 秒停播旧语音、丢弃未说完内容且保留已听上下文。 |
| **pgvector 长期记忆与自动提炼** | Flyway V4 启用 `pgvector` 512 维向量列与 HNSW 余弦索引；对话结束后异步提炼 `preference`（永不过期）与 `episodic`（30 天自动清理），入库前按余弦相似度自动去重合并，内置手机号/身份证/密码拒存护栏与 `memory_paused` 隐私总开关。 |
| **全本地语音与 6GB 显存治理** | CPU 0 显存跑 `SenseVoice-Small`（ASR + 7 类声学情绪）与 `bge-small-zh-v1.5`（~20ms 中文向量）；GPU FP16 单例 + 串行信号量锁跑 `CosyVoice2-0.5B` 5 秒声纹克隆（`.spk.pt` 持久化缓存 + ONNX CPU 分流，峰值显存仅 ~3.4 GB，Edge-TTS 自动兜底）。 |
| **零硬编码热更新架构** | 角色花名册、人设 Prompt、记忆提炼 Prompt、TTS 情绪指令映射与 ASR 标签映射全部外置，支持创作台可视化编辑与保存即热更新，换主题无需改一行代码。 |

---

## 3. 项目目录结构

```text
IOOI/
├── docker-compose.yml                  # PostgreSQL 16 (pgvector) + Redis 7 基础设施编排
├── .env.example                        # 环境变量配置模板（复制为 .env 后填写密钥）
├── docs/                               # 企业级项目文档体系
│   ├── ARCHITECTURE.md                 # 双服务模块全景与 ADR 架构决策
│   ├── MULTI_AGENT_DESIGN.md           # 《头脑特工队》Multi-Agent 多智能体编排专题设计
│   ├── API.md                          # 全量 REST/SSE/内部微服务契约与核心链路时序图
│   └── DATABASE.md                     # 表结构、约束、索引与 Flyway V1~V4 演进设计
├── src/main/
│   ├── java/com/iooi/
│   │   ├── common/                     # 统一异常处理、双认证过滤器、CORS 安全配置
│   │   ├── user/                       # 用户注册/登录/资料管理
│   │   ├── device/                     # 树莓派硬件绑定、SHA-256 Token 签发与撤销
│   │   ├── emotion/                    # 幂等情绪上报、7 类标签归一化与东八区众数趋势
│   │   ├── report/                     # 合并型异步情绪日报 Outbox 状态机
│   │   └── agent/
│   │       ├── council/                # 多小人路由、SSE 接力讨论引擎、防复读护栏、热更新花名册
│   │       ├── llm/                    # 协议无关 LlmGateway（Spring AI DeepSeek / Stub）与白名单
│   │       ├── embedding/              # 协议无关 EmbeddingGateway（本地 /embed、OpenAI 兼容、Stub）
│   │       ├── speech/                 # 协议无关 SpeechGateway（本地 Python 语音服务 / Stub）
│   │       ├── service/                # 会话租约、记忆检索、异步记忆提炼、只读工具、声纹库服务
│   │       └── controller/             # 对话、讨论流、语音流、花名册管理、记忆与声纹接口
│   └── resources/
│       ├── application.yml             # Spring Boot / Spring AI / 网关统一配置
│       ├── db/migration/               # Flyway 版本化 SQL（V1 ~ V4）
│       ├── agents/                     # 默认种子角色花名册（roster.yml）与人设模板（personas/*.txt）
│       ├── prompts/                    # 陪伴对话与后台记忆提炼外置 Prompt 模板
│       └── static/
│           ├── agent-playground.html   # 多小人圆桌剧场（SSE 讨论 + 语音 + 长期记忆面板）
│           └── agent-admin.html        # 三标签创作台（角色工坊 / 声纹实验室 / 剧场规则）
├── scripts/
│   ├── voice_service/                  # 本地 Python AI 微服务（ASR / TTS 克隆 / 文本向量化）
│   │   ├── server.py / routes.py       # FastAPI 入口与 /asr、/tts、/embed、/voiceprint/extract
│   │   ├── asr_engine.py               # SenseVoice-Small (CPU)
│   │   ├── tts_engine.py               # CosyVoice2-0.5B (GPU FP16 + .spk.pt 缓存) + Edge-TTS 兜底
│   │   ├── embedding_engine.py         # BAAI/bge-small-zh-v1.5 (CPU 512 维)
│   │   ├── voice_prompts.json          # 外置情绪指令与 ASR 映射配置（支持免重启热更新）
│   │   └── download_models.py          # 一键拉取模型权重到 models/（零盘符硬编码）
│   └── pi_simulator/                   # 树莓派边缘端客户端与硬件抽象层（HAL）
│       ├── egg_client.py               # 零第三方依赖 CLI（配网/上报/SSE 讨论/语音流/交互模式）
│       └── hardware_hal.py             # 硬件抽象接口、桌面模拟器与树莓派真机接线骨架
└── models/                             # 本地 AI 权重目录（已 .gitignore 排除）
```

---

## 4. 快速启动指南（Quick Start）

### 4.1 环境要求
- **JDK 17** + Maven Wrapper（`./mvnw` / `mvnw.cmd`）
- **Docker Desktop**（运行 PostgreSQL 16 `pgvector` 与 Redis 7）
- **Python 3.10+**（可选：仅运行纯文本/Stub 模式可不启 Python 服务；全本地语音与向量推理推荐 `conda` 独立环境 + NVIDIA 6GB+ 显卡）

### 4.2 第一步：启动数据库与缓存
```powershell
docker compose up -d
```
- PostgreSQL (`pgvector/pgvector:pg16`) 监听 `127.0.0.1:15432`，库名 `emotion_egg`
- Redis 7 监听 `127.0.0.1:26379`

### 4.3 第二步：配置环境变量
```powershell
Copy-Item .env.example .env
```
按需编辑 `.env`：
- 填入 `LLM_API_KEY`（如 DeepSeek Key）即可启用在线大模型；留空则自动降级到本地零成本 `StubLlmGateway`，仍可完整体验全部接口与多小人剧场。
- 如需切换外部 Embedding API（如硅基流动/百炼），将 `EMBEDDING_PROVIDER` 改为 `openai-compatible` 并填入 `EMBEDDING_BASE_URL`、`EMBEDDING_API_KEY`、`EMBEDDING_MODEL`。

### 4.4 第三步：启动本地 Python 语音与向量微服务（端口 `18090`）
详见 [scripts/voice_service/README.md](scripts/voice_service/README.md)：
```powershell
conda activate iooi-voice
cd scripts/voice_service
python download_models.py   # 首次拉取 SenseVoiceSmall / CosyVoice2-0.5B / bge-small-zh-v1.5
python server.py            # 默认监听 http://127.0.0.1:18090，日志输出 logs/iooi-voice.log
```
> 若暂无独立显卡，可执行 `pip install -r requirements.txt && python server.py` 体验零显卡 Edge-TTS 模式。

### 4.5 第四步：启动 Java 后端（端口 `18080`）
在 IDEA 中直接运行 `com.iooi.IooiApplication`，或命令行启动：
```powershell
./mvnw spring-boot:run
```
启动后会自动执行 Flyway `V1 ~ V4` 数据库迁移，日志输出到 `logs/iooi-app.log`（与 `logs/iooi-voice.log` 通过 `X-Trace-Id` 双向关联）。

### 4.6 第五步：体验与联调入口
- **内置多小人圆桌剧场 & 长期记忆面板**：`http://127.0.0.1:18080/agent-playground.html`
- **内置角色工坊 & 声纹实验室创作台**：`http://127.0.0.1:18080/agent-admin.html`
- **独立业务 Web 前端对接**：原赛题独立前端仓库（`emotional_egg`，基于 Tailwind CSS 4，含 `index / login / register / dashboard / profile / profile-edit` 等页面）由前端队友独立维护；本后端已通过 `SecurityConfig` 放行 `localhost:*` / `127.0.0.1:*` CORS，并将原有用户登录、资料与情绪趋势接口全部按 [docs/API.md](docs/API.md) 兼容迁移，直接指向 `http://127.0.0.1:18080` 即可联调。
- **健康检查**：`http://127.0.0.1:18080/healthz`

---

## 5. 树莓派边缘端模拟与硬件对接

本仓库提供零第三方依赖的树莓派客户端 [egg_client.py](scripts/pi_simulator/egg_client.py) 与硬件抽象层 [hardware_hal.py](scripts/pi_simulator/hardware_hal.py)：

```powershell
# 1. 注册、登录并绑定一台树莓派情绪蛋（凭证自动保存到 ~/.iooi_egg_state.json）
python scripts/pi_simulator/egg_client.py register --username pi_user --password secret123
python scripts/pi_simulator/egg_client.py login --username pi_user --password secret123
python scripts/pi_simulator/egg_client.py bind --name "书桌情绪蛋"

# 2. 流式发起多小人圆桌讨论（实时打印灯色 LED / 屏幕动画 LCD / 唤醒记忆 / 语音入队）
python scripts/pi_simulator/egg_client.py discuss --text "明天答辩好紧张，我最喜欢喝冰美式提神" --emotion fear --play-audio

# 3. 模拟树莓派录音直连全链路语音接口（支持 --wav 本地音频回放或 Linux arecord 真机录音）
python scripts/pi_simulator/egg_client.py voice --wav sample.wav --save-audio-dir ./tmp_audio

# 4. 进入交互式桌面模拟终端（支持持续多轮对话、:wav 语音输入、:stop 模拟 Barge-In 打断）
python scripts/pi_simulator/egg_client.py interactive --play-audio
```

> **硬件端真机对接说明**：硬件同学无需修改网络与 SSE 协议代码，只需继承 `EggHardwareAdapter`（参考 `RaspberryPiHardwareSkeleton` 中的 WS2812B NeoPixel、`luma.lcd`、ALSA `arecord`/`aplay` 与物理打断中断引脚骨架），对接 5 个方法即可上机。

---

## 6. 二次开发与零代码换主题

| 想改的内容 | 修改位置 | 是否需要重启 |
| :--- | :--- | :--- |
| 增删角色、改性格 Prompt、改 LED 灯色、绑专属声纹 | 浏览器打开 `agent-admin.html` 或编辑 `data/agents/roster.yml` 与 `personas/*.txt` | **无需重启（热更新）** |
| 调整 TTS 情绪指令词、ASR 情绪映射、BGE 检索指令 | [scripts/voice_service/voice_prompts.json](scripts/voice_service/voice_prompts.json) | **无需重启（保存即热更新）** |
| 调整后台长期记忆提炼规则与过滤策略 | [src/main/resources/prompts/memory-extractor.txt](src/main/resources/prompts/memory-extractor.txt) | 重启 Java 后端 |
| 切换大模型厂商（DeepSeek / 通义 / 硅基流动 / Ollama） | 修改 `.env` 中的 `LLM_BASE_URL` / `LLM_API_KEY` / `LLM_MODEL` | 重启 Java 后端 |

---

## 7. 测试与质量保障

项目包含 **103 个自动化单元与切片/集成测试**，覆盖双认证边界、并发幂等、会话租约、安全护栏、多小人防复读与 Barge-In 打断、异步日报 Outbox、声纹库 CRUD、pgvector 向量编解码、语义召回与去重提炼。

```powershell
# Linux / macOS
./mvnw test

# Windows (PowerShell，需指定 JDK 17 与 ByteBuddy Agent)
$env:JAVA_HOME="C:\Users\moqi\.jdks\corretto-17.0.13"
.\mvnw.cmd test "-Daether.syncContext.named.factory=rwlock-local" "-DargLine=-javaagent:C:\Users\moqi\.m2\repository\net\bytebuddy\byte-buddy-agent\1.18.17\byte-buddy-agent-1.18.17.jar"
```

---

## 8. 详细文档索引

- 🤖 **Multi-Agent 多智能体专题设计（核心特色）**：[docs/MULTI_AGENT_DESIGN.md](docs/MULTI_AGENT_DESIGN.md)（Orchestrator-Workers 范式、五维隔离、防复读硬锁、Barge-In 防记忆污染、Tool Scoping 读写分工）
- 🏛️ **系统架构与决策文档**：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)（Java 六大业务域 + `agent` 子模块全景、Python 6GB 显存治理、6 篇核心 ADR）
- 📘 **全量接口契约与时序图**：[docs/API.md](docs/API.md)（双认证规范、多小人 SSE/Barge-In/记忆全链路时序图、Stage 1~4 REST 与内部 Python `/asr /tts /embed` 契约）
- 🗄️ **数据库与索引设计文档**：[docs/DATABASE.md](docs/DATABASE.md)（10 张核心表、唯一/部分/HNSW 向量索引与 Flyway V1~V4 演进）
- 🎙️ **本地 Python AI 语音与向量服务部署手册**：[scripts/voice_service/README.md](scripts/voice_service/README.md)

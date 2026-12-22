# IOOI 情绪蛋 · Go 后端

本目录 `emotion_database` 是 Go 模块和后端工作目录。以下命令均从这里执行。已有 `.env` 时请保留原配置，首次部署再从模板创建。

[真实模型联调清单](docs/models.md) · [四阶段后端改造方案](docs/backend-roadmap.md) · [智能体架构和六轮演示](docs/agent.md) · [设备长连接、日报队列与压测结果](docs/realtime.md) · [模拟设备与接口说明](#模拟设备与接口说明)

当前分支包含数据服务、可选陪伴智能体、设备长连接与 Redis 日报队列。Go 与 PostgreSQL 可独立运行。默认模拟对话与向量模型，工具实际查询数据库。已提供可选的兼容 HTTP 适配器。下图中的 Python 与硬件能力来自 2024 原型，当前无需外部模型服务。

面向青少年的情绪陪伴硬件与数据平台。硬件端完成情绪感知与多模态反馈，云端负责数据留存、趋势分析与社区互动，用户通过 Web 端回顾自己的情绪变化。

> 本项目为竞赛作品，曾获 2024 中美青年创客大赛中美赛区二等奖、厦门赛区一等奖，并参加 2024 海峡两岸信息创新创业大赛。

---

## 系统架构

```
┌─────────────────┐        ┌──────────────────┐        ┌─────────────────┐
│  端 · 情绪蛋硬件  │        │   云 · Go 后端    │        │  前端 · 用户侧   │
│                 │        │                  │        │                 │
│  录音采集        │  HTTP  │  设备接入         │  HTTP  │  情绪看板        │
│  情绪识别        │ ─────► │  账号体系         │ ◄───── │  社区广场        │
│  生成建议        │  上报  │  互动存储         │  查询  │  个人主页        │
│  语音与表情反馈   │        │  趋势聚合         │        │  登录注册        │
└─────────────────┘        └──────────────────┘        └─────────────────┘
       Python                 Gin + GORM                    HTML + JS
                              PostgreSQL
```

三层的职责边界：

- **端**：感知与反馈闭环。采集语音、识别情绪、生成陪伴建议、合成语音并播放对应情绪的表情动画。算力与网络受限，因此交互必须低延迟，网络异常时需本地缓存。
- **云**：数据中枢。承接设备上报、管理账号与设备归属、按时间维度聚合情绪趋势、维护社区内容。
- **前端**：数据呈现。用户与家长查看历史趋势和社区内容。

---

## 技术栈

| 层次 | 技术 | 选型理由 |
|------|------|----------|
| 后端语言 | Go 1.23 | 静态编译、单二进制部署，适合资源受限的边缘场景 |
| Web 框架 | Gin | 路由与中间件模型清晰，生态成熟 |
| ORM | GORM | 模型定义即表结构，开发期迭代快 |
| 数据库 | PostgreSQL | 需要窗口函数与 `mode()` 聚合来完成情绪众数统计 |
| 认证 | JWT (HS256) | 无状态，用于用户登录，设备使用独立随机凭证 |
| 密码存储 | bcrypt | 自带盐值与计算成本，抗彩虹表与暴力破解 |
| 前端 | 原生 HTML + ES Module + Tailwind | 页面规模小，引入构建链的收益低于维护成本 |
| 部署 | Docker Compose | 一条命令拉起数据库与应用，降低他人复现成本 |

---

## 快速开始

### 前置要求

- Docker Desktop（推荐，无需本地安装 PostgreSQL）
- 或：Go 1.23+ 与 PostgreSQL 14+

### 方式一：容器启动（推荐）

沿用此前的 Compose 项目名 `iooi-emotionegg-2025-jsjds`，以复用原有数据卷。若旧部署指定过其他项目名，启动时继续使用 `docker compose -p 原项目名`。

```bash
# 1. 准备配置
cp -n .env.example .env

# 2. 生成 JWT 密钥并填入 .env 的 JWT_SECRET
openssl rand -base64 32

# 3. 启动数据库与应用
docker compose up -d --build

# 4. 确认服务已就绪
curl http://localhost:8080/healthz
```

停止服务：`docker compose down`
连同数据一起清除：`docker compose down -v`

### 方式二：本地运行后端

```bash
cp -n .env.example .env
# 确认 .env 中 DB_HOST 指向本地数据库，并填写 JWT_SECRET

go mod download
go run .
```

服务默认监听 `http://localhost:8080`。

前端为静态页面，用任意静态服务器打开即可：

```bash
cd ../emotional_egg/public
python -m http.server 5500
```

> 前端 `src/js/config.js` 中的 `baseURL` 目前指向 `http://localhost:8080`，部署时需同步修改。

---

## 模拟设备与接口说明

后端启动后，在后端目录打开另一个终端执行以下命令。需要本机 Go 1.23.2 或更高版本。

```sh
go run ./cmd/simulator
```

默认访问 http://localhost:8080。可用 `-url` 指向其他测试服务。每次运行会创建一个随机演示账号，在终端打印登录信息，绑定一台模拟设备，写入最近三天的三条预设记录并重传一次。程序撤销设备后核对记录数和年度趋势。演示账号与记录会保留，建议使用本地开发库。启动上文的静态站点后，在 http://localhost:5500/login.html 登录即可查看。

### WebSocket 与异步日报

在 emotion_database 目录执行 `go run ./cmd/simulator -ws`，模拟设备上报、重连去重和并行识别。设备通过 `GET /api/device/ws` 升级连接，使用设备 Bearer 凭证。Compose 运行内部 Redis，直接运行 Go 时 REDIS_ADDR 为空会暂停消费，保留待处理日报。详见 [消息协议与性能测试](docs/realtime.md)。

### 智能体演示

在 emotion_database 目录执行 `go run ./cmd/simulator -agent`，可查看六轮模拟对话、跨会话记忆检索、历史回顾和多工具调用。最后一轮用“测验”检索“数学考试”，可验证无相同子串时的模拟语义召回。

设备通过 `POST /api/agent/turns` 发起对话。用户可查询运行记录，主动保存、暂停或删除长期记忆。详情见 [第二阶段接口与架构](docs/agent.md)。设置 `AGENT_MODE=off` 并重启可关闭对话入口，基础上报和看板继续工作。更新 Compose 部署时需重新构建应用镜像。

### 公开接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/healthz` | 检查数据库连通性，正常返回 200 |
| POST | `/user/register` | 注册，用户名重复返回 409 |
| POST | `/user/login` | 登录，返回 JWT |

### 设备上报

先用用户 JWT 调用 `POST /api/devices`，请求体为 `{"name":"我的情绪蛋"}`。201 响应包含 device_id 和仅返回一次的 device_token。保存两者，撤销时需要编号。

上报使用 `POST /api/emotion/upload`，携带 `Authorization: Bearer <device_token>` 与 `Content-Type: application/json`。

```json
{
  "event_id": "offline-001",
  "occurred_at": "2025-01-01T08:20:00+08:00",
  "text": "今天完成了笔记整理。",
  "emotion_label": "happy",
  "suggestion": "[模拟] 今天辛苦啦！"
}
```

前四项必填。时间为带时区的 RFC3339 字符串。可选字段还有 audio_path、video_path、network_state。情绪支持 happy、neutral、sad、angry、fear、disgust、surprise，兼容 calm 和 disgusted。设备需在本地保留首次发出的事件内容，补传沿用原始时间和编号。首次返回 `{"id":1,"duplicate":false}`，重复返回相同 ID 和 duplicate=true，同一编号的内容变化返回 409。

### 用户接口

请求头携带 `Authorization: Bearer <JWT>`。服务端只使用认证身份，忽略客户端传递的 user_id。无凭证、凭证类型错误或已撤销的设备凭证返回 401。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/devices/:id/status` | 查看本机在线和撤销状态 |
| GET | `/api/reports/YYYY-MM-DD` | 查看异步日报的状态和情绪计数 |
| POST | `/api/reports/YYYY-MM-DD/retry` | 重放已失败的本人日报 |
| POST | `/api/devices` | 创建绑定到当前用户的逻辑设备 |
| DELETE | `/api/devices/:id` | 撤销本人的设备凭证，保留历史记录 |
| GET | `/api/emotion/all?date=2025-01-01&page=1&page_size=50` | 交互数组，按时间和 ID 倒序。省略日期查全部日期，每页默认 50，最多 100 |
| GET | `/api/emotion-years` | 有记录的年份，降序 |
| GET | `/api/emotions/dominant?filter=week&year=2025&month=1&week=1` | 按上海时间返回每个时段的情绪众数 |
| GET | `/log/user/profile` | 获取当前用户资料与互动记录数 |
| PUT | `/log/user/profile` | 修改签名与头像 |
| GET | `/log/user/lastInteraction` | 获取最近一次互动，用于看板顶部展示 |
| GET | `/log/community/posts` | 获取社区帖子列表 |
| POST | `/log/community/post` | 当前用户发布社区帖子 |

---

趋势查询中 year 必填。filter=year 按月汇总，month 需补 month 并按周汇总，week 需补 month 和 week 并按日汇总，day 需补 month 和 day 并按小时汇总。每月第一周从 1 日到首个周日，月末截断，最多六周。无记录的时段省略。日内原文及建议改从明细接口分页读取。

## 验证

在后端目录运行 `./scripts/test-backend.ps1 -Load` 自动创建临时 PostgreSQL、Redis，完成 Go 检查、集成测试和并发压测后回收容器。需要 Go、PowerShell 和 Docker。加长测试使用 `-Soak`。手动执行时，Redis 测试需要额外设置 `EGG_TEST_REDIS` 为测试实例的 host:port。

在 emotion_database 目录执行 `go test ./...` 和 `go vet ./...`。未配置 EGG_TEST_DSN 时跳过数据库集成测试。以下 PowerShell 示例使用专用测试数据库，账号需要建 schema 权限。测试在随机命名的 schema 内迁移、写入并清理数据。

```powershell
$env:EGG_TEST_DSN = 'host=localhost port=5432 user=postgres password=测试库密码 dbname=emotion_test sslmode=disable'
go test -count=1 -v ./router ./service
```

## 目录结构

```
.
├── config/                # 配置加载，统一读取环境变量
├── realtime/            # 长连接与消息队列
├── queue/               # Redis 分发与后台消费
├── provider/            # 可选的对话与向量 HTTP 适配器
├── agent/               # 模型接口、决策循环、工具与模拟模型
├── cmd/simulator/        # 模拟设备和预设反馈
├── service/              # 设备、事件与时间区间规则
├── repository/           # 数据写入与统计查询
├── controller/            # HTTP 处理器
├── database/              # 数据库连接与自动迁移
├── middleware/            # JWT 鉴权中间件
├── model/                 # 数据模型定义
├── router/                # 路由注册与 CORS
├── Dockerfile
├── main.go                   # 程序入口
├── docs/                     # 架构、接口和压测报告
├── scripts/                  # 本地验证脚本
├── docker-compose.yml         # PostgreSQL + Redis + 后端编排
├── .env.example               # 环境变量模板
└── README.md
```

---

## 分支说明

本仓库按参赛年份与赛事划分分支，各分支留存对应阶段的完整实现与设计材料：

| 分支 | 内容 |
|------|------|
| `2025-jsjds` | 当前主线。Go 后端 + Web 前端，含容器化与配置管理 |
| `2024-China-Us-Young-Maker-Competition` | 中美青年创客大赛版本。端侧 Python 实现，含情绪识别 Agent、语音合成与表情播放，附设计文档与答辩材料 |
| `2024-Cross-Strait-Information-Innovation-Competition` | 海峡两岸信息创新创业大赛版本 |

端侧感知与反馈能力在 2024 分支中实现，当前主线聚焦云端与前端。

---

## 数据模型

| 表 | 说明 |
|----|------|
| `users` | 账号信息：用户名、邮箱、密码哈希、签名、头像 |
| `sessions`、`messages` | 按用户、设备和会话键隔离短期上下文 |
| `agent_runs`、`tool_calls` | 智能体回复和工具执行摘要 |
| `memories` | 用户主动保存的限时记忆 |
| `daily_reports` | 按用户与日期合并的任务版本、重试状态与情绪统计 |
| `devices` | 逻辑设备、用户绑定、凭证摘要及撤销状态 |
| `emotion_interactions` | 每次互动的快照：语音文本、情绪标签、AI 建议、音视频路径、时间戳、所属周 |
| `community_posts` | 社区帖子：内容、点赞数、作者 |
| `comments` | 帖子评论 |

---

## 已知限制

以下问题是当前版本的已知技术债，已排入后续迭代：

- 情绪记录中的音视频字段保存的是路径字符串，尚未实现文件上传与对象存储，当前要求端与后端共享文件系统。
- 当前设备由登录用户直接创建，尚未接入实体硬件配对流程。
- 数据库结构依赖 GORM `AutoMigrate` 增量同步，尚未引入版本化迁移。
- 前端 `baseURL` 为硬编码，缺少多环境配置。

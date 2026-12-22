# 第三阶段 · 设备通信、异步日报与并发测试

Go 服务与 PostgreSQL 独立承担数据读写。Redis 用于分发日报任务，模型保持 mock 模式。设备端既可走 HTTP，也可使用同一凭证建立 WebSocket。真实硬件、媒体编码和模型供应商不在本次验证范围内。

## 快速演示

先按 [README](../README.md) 配置根目录 .env，保持 AGENT_MODE=mock 和 EMBEDDING_MODE=mock。在仓库根目录执行以下命令。

```powershell
docker compose up -d --build
cd emotion_database
go run ./cmd/simulator -ws
```

模拟器注册独立账号并绑定设备，发送一次上报，重连后用相同编号和原始时间重传，校验服务端复用了同一个记录 ID。之后发送模拟语音样本，打印已有智能体回复与日报状态，最后撤销设备。日报在后台生成，第一次查询可能返回 pending。

Compose 使用独立的内部 Redis 及 AOF 卷，不占用宿主机的 6379。直接运行 Go 程序时可在 emotion_database/.env 设置 REDIS_ADDR、REDIS_PASSWORD 和 QUEUE_KEY。地址为空会停用消费者，保留 PostgreSQL 中的待处理记录。不同环境共用 Redis 时请使用不同的 QUEUE_KEY。

## WebSocket 协议

连接地址为 `ws://localhost:8080/api/device/ws`。握手头使用 `Authorization: Bearer <device_token>`，沿用 [设备绑定](../README.md#设备上报) 流程。部署到外网时应在 TLS 终止代理后使用 wss。用户 JWT 不可用于设备握手。业务消息逐条复核凭证。每条消息是一个 UTF-8 JSON 文本帧，最大 128 KiB。

| type | 用途 | 必填字段 |
|---|---|---|
| upload | 上报或补传，复用 HTTP 幂等规则 | event_id、occurred_at、text、emotion_label |
| turn | 调用已配置的对话引擎 | 同上，另需 session_key |
| sample | 模拟语音输入，仅 mock 对话模式开放 | event_id、occurred_at、session_key、sample.transcript，sample.label 可选 |
| cancel | 取消同连接中排队或正在执行的任务 | 原 event_id |
| ping | 应用层探活 | 可选 event_id，响应 pong |

```json
{
  "type": "sample",
  "event_id": "clip-102",
  "occurred_at": "2025-04-02T18:04:00+08:00",
  "session_key": "after-school",
  "sample": {"transcript": "最近的情绪趋势怎么样？", "label": "happy"}
}
```

- 成功返回 type=ack，带原 event_id 和 data。上报 data 含 id、duplicate，对话 data 包含 run_id、reply、asset_id 等字段。断线未收到确认时，设备应保留原事件，使用相同编号、时间、会话和内容重试。设备负责重连和离线缓存。
- 失败返回 type=error 和 error。busy、retry 可退避重试，in_progress 表示当前连接已在处理该编号，conflict 表示编号已用于不同内容。取消成功会返回 cancelled，已结束的任务返回 not_pending。取消只中断仍在处理的工作，不回滚已提交的记录。
- [连接管理器](../emotion_database/realtime/hub.go) 将读取、业务处理、写入分开。同一进程内同设备的新连接替换旧连接，旧连接退出不会移除新连接。每个连接串行执行业务，待执行上限 8 条，待发送上限 16 条。发送缓冲耗尽或单次写超过 5 秒会关闭连接。每 15 秒发送协议 Ping，45 秒未收到协议 Pong 会断开。自定义 JSON ping 不替代协议 Pong。
- [模拟识别](../emotion_database/service/perception.go) 最多同时接收 16 个识别任务，使用 errgroup 并行等待转录与情绪结果。转录失败终止该轮，缺失或无效情绪回退 neutral。不会读取麦克风，也不发送音频。
- 用户用 JWT 查询 `GET /api/devices/:id/status` 获取 online 和 revoked。撤销凭证会断开本机已有连接。连接表只在单个 Go 进程内共享，跨实例在线状态与跨节点踢线仍需额外协调。

## Redis 日报队列

```mermaid
flowchart LR
    A[HTTP 或 WebSocket 上报] --> B[PostgreSQL 事务]
    B --> C[保存交互]
    B --> D[同用户同日的日报版本递增]
    D --> E[扫描未完成版本]
    E --> F[Redis 有序集合只存日报 ID]
    F --> G[两个消费者并行取任务]
    G --> H[按上海时间重算当日分布]
    H --> I{版本仍相同}
    I -->|是| J[写入计数和完成版本]
    I -->|否| E
```

1. [写入路径](../emotion_database/repository/emotion.go) 同时保存事件与日报任务。重复事件不会递增版本。按用户和自然日合并任务，避免每条交互都生成一个队列项。
2. [分发器](../emotion_database/queue/queue.go) 每 250 ms 扫描最多 128 条到期任务，通过 SKIP LOCKED 领取并设置 10 秒可见性期限。Redis 使用 ZADD NX 去重和 ZPOPMIN 原子领取，不存对话内容、用户令牌或模型输入。
3. [消费者](../emotion_database/repository/report.go) 从 PostgreSQL 重算当天全部记录，以版本条件写回。遇到更新的版本会重新安排计算。Redis 中断、发布失败或领取后进程退出时，未完成版本在期限后重新投递。这里保证的是可重复投递和幂等写回，计算可能重复执行。
4. 计算错误按 1、2、4、8 秒退避，累计 5 次进入 failed。处理期间数据库完全不可用等无法记录失败的情况依靠可见性期限恢复。Redis 的连接错误不计入单个日报的失败次数。
5. 用户通过 `GET /api/reports/YYYY-MM-DD` 查看本人的日报，status 为 pending、ready 或 failed。只有 ready 对应最新版本。可通过 `POST /api/reports/YYYY-MM-DD/retry` 重放本人的 failed 任务。已有历史数据不会自动全库回填，同日有新上报时会纳入统计。

/healthz 检查 PostgreSQL。Redis 离线时基础读写仍可用，日报保持待处理。服务收到退出信号后停止分发和消费，关闭长连接并等待 HTTP 请求结束。

## 可重复验证

以下 PowerShell 脚本在随机回环端口启动一次性 PostgreSQL 16 和 Redis 7.0 容器，使用独立 schema 和 Redis 键。结束后清理当前脚本创建的容器。无需读取开发环境数据库。

```powershell
./scripts/test-backend.ps1
./scripts/test-backend.ps1 -Load
./scripts/test-backend.ps1 -Soak
```

- 默认执行 go vet、go build 和集成测试。-Race 可选，需要支持 Go 竞态检测的 C 工具链。仓库提供 [Linux CI](../.github/workflows/backend.yml)。
- -Load 每连接 24 次，-Soak 每连接 240 次。两者均运行 1、8、32 个连接的上传和模拟对话，并另外测量识别的串并行耗时。
- 也可在 emotion_database 下设置 EGG_TEST_DSN 和 EGG_TEST_REDIS，执行 `go test -count=1 ./...`。并发测试还需 EGG_LOAD=1，加长版再设 EGG_SOAK=1。未配置时相应测试会跳过。

## 故障恢复与竞态检查

独立 Linux 容器中运行 Go 服务，先只启动 PostgreSQL。模拟器完成上报、重连重传和对话后，数据库中的日报版本为 2，完成版本为 0。再启动 Redis，5 秒后检查完成版本已追平至 2，统计为 happy 和 neutral 各一次。停止服务时进程退出码为 0。另在 Linux Go 1.23 容器中使用独立 PostgreSQL、Redis 执行 `go test -race -count=1 ./...`，全部通过。

## 本机测试记录

环境为 Windows amd64、Go 1.23.4、i7-12700H、Docker Desktop PostgreSQL 16 与 Redis 7.0，连接池上限 24，两个队列消费者。客户端和 Go 服务运行在同机同进程，使用真实环回 WebSocket。每条连接收到上一条确认后才发送下一条。对话请求会读取历史并调用真实趋势查询，模型决策使用本地规则。计时从发送到收到有效确认，不含连接建立、识别模拟、Redis 异步生成日报的等待时间。

| 消息 | 连接 | 成功数 | 错误 | 每秒确认 | P50 ms | P95 ms | P99 ms | 最后确认至日报追平 ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| upload | 1 | 240 | 0 | 107.0 | 8.76 | 14.70 | 17.30 | 159 |
| upload | 8 | 1920 | 0 | 724.9 | 9.91 | 15.29 | 19.54 | 160 |
| upload | 32 | 7680 | 0 | 1855.8 | 16.20 | 24.74 | 31.14 | 369 |
| turn | 1 | 240 | 0 | 30.2 | 31.36 | 47.94 | 61.37 | 213 |
| turn | 8 | 1920 | 0 | 226.9 | 33.78 | 43.27 | 61.89 | 57 |
| turn | 32 | 7680 | 0 | 469.8 | 65.53 | 89.30 | 106.52 | 216 |

加长版共 19,680 次请求，六组均验证数据库日报的完成版本与事件数一致。日报追平时间按 50 ms 轮询，包含检测误差。整组约 45 秒，未测公网、真实推理、长时间稳定性和容量上限。

独立微基准给转录设置 60 ms 延迟、情绪识别设置 40 ms 延迟，各执行 20 次。串行平均 100.68 ms，并行平均 60.48 ms。这个对比验证两个独立等待可以重叠，不能用于估算真实模型加速比。

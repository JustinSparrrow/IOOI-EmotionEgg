# 第二阶段 · Go 陪伴智能体

这是一条可选的同步对话链路。默认使用本地模拟对话模型、模拟向量模型和预设动画清单，交互存储、会话上下文、工具查询、执行记录和权限检查都使用实际服务。无需模型密钥、GPU 或额外数据库扩展。

## 运行六轮演示

按 [README](../README.md) 启动最新后端和 PostgreSQL。使用 Compose 时要重建 app 镜像。默认 AGENT_MODE=mock 和 EMBEDDING_MODE=mock。将 AGENT_MODE 设为 off 后重启可关闭对话入口，原有上报和用户查询继续工作。

```sh
cd emotion_database
go run ./cmd/simulator -agent
```

模拟器创建独立账号与设备，打印演示登录信息，最后撤销设备。账号、记忆和对话记录会保留，建议使用测试库。去掉 -agent 即可测试原始设备上报。

| 用户输入 | 预期行为 |
|---|---|
| 明天有数学考试。 | 直接回复。模拟器随后以用户身份单独保存“数学考试” |
| 今天真的好烦。 | 新会话调用 search_memory，找到用户保存的记忆后询问是否有关 |
| 不是考试，是和朋友吵架了。 | 接受纠正，不再自动关联这条记忆 |
| 上次说了什么？ | 调用 get_recent_interactions，读取同设备上一条交互 |
| 最近的情绪趋势如何？也看看动画。 | 先查 get_emotion_trend，再查 list_feedback_assets，第三次模型决策生成结构化回复 |
| 你记得测验吗？ | 换到独立会话，用“测验”召回没有该字面子串的“数学考试” |

模拟模型按关键词选择动作。这里只验证程序控制流，不能据此评价真实模型的理解能力、召回率或推理延迟。七种角色各有一个模拟资源 ID。用户生气时可返回平静的中立角色。系统不执行媒体播放。

## 从输入到回复

```mermaid
sequenceDiagram
    participant D as 设备
    participant G as Go 服务
    participant P as PostgreSQL
    participant E as Agent Engine
    participant M as Model
    D->>G: POST /api/agent/turns
    G->>P: 按设备和事件编号保存原始交互
    G->>P: 原子领取会话租约，检查已有运行记录
    alt 重试
        P-->>G: 已保存的结果
    else 新事件
        G->>E: 本轮输入、最近四轮消息、只读工具
        loop 最多四次模型决策
            E->>M: 输入、工具 JSON Schema、已有观察
            M-->>E: 请求一个工具或直接回复
            opt 请求工具
                E->>G: 校验参数，调用绑定当前身份的工具
                G-->>E: 返回实际查询结果
            end
        end
        E-->>G: 校验后的回复或降级反馈
        G->>P: 短事务校验租约，保存结果和消息并释放租约
    end
    G-->>D: 返回运行编号、回复、角色、语气和资源 ID
```

- [服务入口](../emotion_database/service/agent.go) 先复用第一阶段上报逻辑，再以用户、设备和 session_key 隔离短期会话。相同事件只对应一次已提交的执行。更改会话或内容后复用编号返回 409。补传旧事件走 /api/emotion/upload，避免产生新回复。
- [执行引擎](../emotion_database/agent/engine.go) 每次调用 Model.Next 只接受一个动作。最多三次工具执行、四次模型决策。保留最近八条消息，每条最多 256 个字符。总预算按序列化输入输出累计 64 KiB，回复最多 512 个字符。模型与工具须遵守 context 的 8 秒协作式超时。真实供应商的分词和计费限制留给模型适配器。
- [工具注册表](../emotion_database/agent/tools.go) 公开 JSON Schema。统一验证参数长度、类型和未知字段。调用方无法指定 user_id、设备编号、SQL 或任意资源地址。未知工具、超限、模型报错或无效输出返回 degraded 与预设反馈。工具轨迹只保存名称、状态和耗时。
- [会话协调](../emotion_database/repository/turn.go) 通过 PostgreSQL 条件 UPDATE 领取 15 秒租约，返回单调递增的版本号。并发请求在事务外等待，重试间隔从 20 ms 增到 160 ms。执行模型和等待网络时不保留数据库连接。工具只在查询和写入时借用连接。
- 完成时在一个短事务内校验版本与数据库时间，写入运行记录、消息、工具摘要和看板回复并清空租约。取消时尝试单独释放，进程中断时由租约自然到期。过期的旧请求无法保存结果或释放新租约。对话请求总期限 10 秒，收到 503 时用相同事件重试。会话串行化不保证严格到达顺序。数据库只提交一次结果，崩溃重试仍可能重复调用模型。

## 调用接口

先按 [设备绑定说明](../README.md#设备上报) 获取设备凭证。以下请求使用 JSON 和 Authorization 头。

### 设备对话

`POST /api/agent/turns` 使用 Bearer 设备凭证。各轮使用不同 event_id，多轮对话复用 session_key。不要提交 suggestion。

```json
{
  "event_id": "turn-101",
  "session_key": "after-school",
  "occurred_at": "2025-04-02T17:10:00+08:00",
  "text": "最近情绪趋势如何？播放动画。",
  "emotion_label": "sad"
}
```

成功响应包含 run_id、interaction_id、session_id、status、steps、reply、persona、tone、asset_id、tools 和 created_at。降级时还会返回 reason。历史明细的 suggestion 展示智能体回复。原上报和对话共用设备事件编号空间。

### 用户管理

下列接口使用 Bearer 用户 JWT。访问其他账号的记录返回 404。

| 方法与路径 | 用途 |
|---|---|
| GET /api/agent/runs/:id | 按 run_id 查看回复和工具调用顺序 |
| POST /api/agent/memories | 主动保存一条记忆，例如 `{"interaction_id":1,"content":"数学考试"}`，来源必须属于本人 |
| GET /api/agent/memories | 查看有效记忆 |
| DELETE /api/agent/memories/:id | 删除指定记忆 |
| PUT /api/agent/memory-preference | `{"paused":true}` 暂停长期记忆检索，传 false 恢复 |
| GET /log/user/profile | memory_paused 表示当前暂停状态 |

用户明确提交的记忆最多 160 字符，30 天后查询自动排除。当前未做物理过期清理。暂停和删除只作用于长期记忆检索，已保存的交互、消息与历史回复仍然存在。模拟器只对演示账号保存一条预设记忆。

### 只读工具

| 工具 | 参数 | 数据范围 |
|---|---|---|
| get_recent_interactions | limit 为 1 到 5 | 本人当前设备，本轮之前，按事件时间和 ID 排序，每条截取 160 字符 |
| get_emotion_trend | days 为 1 到 30 | 本人全部设备，截至本轮的滚动时间窗口，包含当前互动，按情绪计数 |
| search_memory | query 为 1 到 32 字符，或 latest 为 true | 本人有效记忆，按子串和语义混合检索或取最近记录，最多三条 |
| list_feedback_assets | 空对象 | 服务端预设的七种角色与动画编号 |

## 长期记忆检索

[检索实现](../emotion_database/repository/search.go) 只检索用户主动保存、未过期且未暂停的记忆。latest 模式直接按新旧顺序取数。带查询词时，子串命中优先，其余按余弦相似度降序，同分优先新记录，最多返回三条。默认阈值 0.55 是演示参数，实际模型上线前需要用样本重新标定。

- 保存时同步生成向量，向量和模型空间标识保存在 memories 表的 JSONB 和文本列中，不通过用户接口返回。查询按用户每页取 64 条，在 Go 中精确计算相似度。内存受分页限制，时间与个人有效记忆总量线性相关。尚未使用 pgvector 或近似索引。
- [模拟向量](../emotion_database/agent/embedding.go) 采用少量中文同义概念和字符特征，供离线测试。未覆盖的语义或字符特征冲突可能造成漏召回、误召回。切换模型后不会混用不同空间或维度的向量。每次语义检索最多补算两条旧数据，尚未补算的记录仍可用子串查到。
- 每次向量调用限时 900 ms。保存时失败仍保留文本，查询时失败回退到子串匹配。模型空间由服务地址和模型名区分。同名升级模型时请同时更新模型别名，以便触发重建。

## 模型适配与数据边界

[兼容客户端](../emotion_database/provider/compatible.go) 实现 Model 和 Embedder 两个接口。默认不调用外部服务。两个模式可以分别取 mock、off 或 compatible。对话 off 关闭新对话，向量 off 仅使用子串检索。两者同时设为 mock 可在完全离线的模型环境下运行。

| 配置 | 用途 |
|---|---|
| AGENT_MODE、EMBEDDING_MODE | 分别选择对话和向量后端 |
| MODEL_BASE_URL | 兼容服务公共前缀，含版本路径，例如 http://127.0.0.1:9000/v1。非本机回环地址必须使用 HTTPS |
| MODEL_API_KEY | 可选 Bearer 令牌，仅通过本地环境配置 |
| CHAT_MODEL | 启用兼容对话时必填 |
| EMBEDDING_MODEL | 启用兼容向量时必填 |

启用兼容对话会向配置的服务发送当前文本、情绪、短期历史和工具返回内容。启用兼容向量会发送查询词、用户新保存的记忆和按需补算的旧记忆。演示请使用合成数据。切换服务前确认数据授权与服务端保留策略。凭证和服务原始错误响应不写入运行记录。

对话请求拼接 /chat/completions，使用非流式单工具调用，按原始 tool_call_id 回传观察结果。每次请求 max_tokens 为 1024。模型须在 stop 时返回含 text、tone、persona、asset_id 的 JSON 字符串。向量请求拼接 /embeddings，接收单条浮点向量，拒绝空向量、零向量和超过 8192 维的结果。客户端禁用重定向，并限制响应体为 1 MiB。当前仅通过本机模拟 HTTP 服务验证协议，尚未调用真实供应商。

## 测试

```sh
go test -count=1 ./agent ./service ./provider
go test -count=1 -v ./router
```

第二条命令需要按 README 设置 EGG_TEST_DSN，否则集成测试跳过。测试覆盖直接回复、工具往返、输入校验、超时、预算、跨用户隔离、暂停与删除记忆、并发重传、降级回放及关闭对话后的基础上报。另有单连接池阻塞模型测试、租约失效测试、语义召回与旧向量补算测试。

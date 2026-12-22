# 第二阶段 · Go 陪伴智能体

这是一条可选的同步对话链路。只有模型决策和动画资源清单使用本地预设，交互存储、会话上下文、工具查询、执行记录和权限检查都使用实际服务。无需模型密钥、GPU 或额外数据库扩展。

## 运行五轮演示

按 [README](../README.md) 启动最新后端和 PostgreSQL。使用 Compose 时要重建 app 镜像。默认 AGENT_MODE=mock，设为 off 后重启服务可关闭对话入口，原有上报和用户查询继续工作。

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
    G->>P: 锁定会话，检查已有运行记录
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
        G->>P: 原子保存执行、消息、调用摘要和看板回复
    end
    G-->>D: 返回运行编号、回复、角色、语气和资源 ID
```

- [服务入口](../emotion_database/service/agent.go) 先复用第一阶段上报逻辑，再以用户、设备和 session_key 隔离短期会话。相同事件只对应一次已提交的执行。更改会话或内容后复用编号返回 409。补传旧事件走 /api/emotion/upload，避免产生新回复。
- [执行引擎](../emotion_database/agent/engine.go) 每次调用 Model.Next 只接受一个动作。最多三次工具执行、四次模型决策。保留最近八条消息，每条最多 256 个字符。总预算按序列化输入输出累计 64 KiB，回复最多 512 个字符。模型与工具须遵守 context 的 3 秒协作式超时。真实供应商的分词和计费限制留给模型适配器。
- [工具注册表](../emotion_database/agent/tools.go) 公开 JSON Schema。统一验证参数长度、类型和未知字段。调用方无法指定 user_id、设备编号、SQL 或任意资源地址。未知工具、超限、模型报错或无效输出返回 degraded 与预设反馈。工具轨迹只保存名称、状态和耗时。
- [存储层](../emotion_database/repository/agent.go) 用会话行锁串行处理同一会话。当前同步原型在决策期间占用事务连接，工具查询使用独立连接。接入高延迟远程模型前应调整为短事务领取任务、执行后按运行编号提交，并增加取消与超时回收。存储事务失败可能返回 500，但原始事件已保存，可用原请求重试。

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
| search_memory | query 为 1 到 32 字符，或 latest 为 true | 本人有效记忆，按字面子串检索或取最近记录，最多三条 |
| list_feedback_assets | 空对象 | 服务端预设的七种角色与动画编号 |

## 替换模型与测试

实现 [Model 接口](../emotion_database/agent/engine.go)，将 Input.Tools 转成模型工具描述，将 Observations 转成对应工具调用及返回消息。适配器只返回 Decision，工具执行和身份注入留给 Go。当前在 [路由装配处](../emotion_database/router/routes.go) 注入 MockModel，未引入 Eino、外部模型 SDK 或向量数据库。

```sh
go test -count=1 ./agent ./service
go test -count=1 -v ./router
```

第二条命令需要按 README 设置 EGG_TEST_DSN，否则集成测试跳过。测试覆盖直接回复、工具往返、输入校验、超时、预算、跨用户隔离、暂停与删除记忆、并发重传、降级回放及关闭对话后的基础上报。

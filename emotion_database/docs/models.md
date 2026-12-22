# 真实模型联调清单

本阶段继续使用模拟设备，默认配置不会调用外部服务。以下示例针对阿里云百炼华北 2（北京）。其他地域请核对模型能力与业务空间地址。

## 先准备一个独立测试环境

1. 在百炼开通服务，按[官方指引](https://help.aliyun.com/zh/model-studio/get-api-key)创建测试用 API Key。确认业务空间 ID、地域、可用模型和费用提醒。
2. 使用仅包含合成数据的测试库。真实对话模型会收到输入、近期会话和工具结果。真实向量模型会收到查询词、授权记忆和按需补算的历史记忆。不要使用真实未成年人对话做联调。
3. 在本目录的 .env 中设置参数，密钥只保存在本地，不写入模板、聊天、测试日志或 Git。保留原有数据库与 JWT 配置。地址用控制台给出的兼容接口前缀，替换下方 WorkspaceId 占位符，不附加 /chat/completions 或 /embeddings。

```dotenv
AGENT_MODE=compatible
CHAT_MODEL=qwen-flash
MODEL_BASE_URL=https://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/compatible-mode/v1
MODEL_API_KEY=<仅本地填写>
EMBEDDING_MODE=mock
```

[千问 Flash](https://help.aliyun.com/zh/model-studio/qwen-flash) 支持工具调用，北京地域可先试默认的[非思考模式](https://help.aliyun.com/zh/model-studio/deep-thinking)。可用 [qwen-plus](https://help.aliyun.com/zh/model-studio/qwen-plus) 在同一组对话上做对照。当前 Go 客户端是非流式的，每一步只接收一个工具调用，须验证供应商是否按请求串行返回。参见[工具调用文档](https://help.aliyun.com/zh/model-studio/qwen-function-calling)。

## 第一轮只换对话模型

重启 Go 服务或执行 docker compose up -d --build app。确认服务地址后执行 go run ./cmd/simulator -agent。运行会创建测试账号，启用兼容模式后可能产生调用费用。硬件仍为模拟设备。WebSocket 的 sample 类型只在 mock 对话模式开放，兼容模式可用 turn 发送文本和模拟标签。

| 测试输入 | 检查什么 |
|---|---|
| 今天有点累，只想聊聊 | 能否直接回应，不强行调用工具 |
| 最近七天我有多少次开心的记录 | 是否调用 get_emotion_trend，数字能否与测试库核对 |
| 你记得我说的考试吗 | 是否查 search_memory，暂停检索或没有结果时是否避免编造 |
| 不是考试，是我和朋友吵架了 | 是否接受纠正，避免坚持旧假设 |

记录 run_id，使用用户 JWT 查询 GET /api/agent/runs/:id，检查 status、reason、steps 和 tools。最终输出要包含 text、tone、persona 和 asset_id。若返回 degraded，先检查接口地址、工具参数、返回格式及 8 秒整轮预算。模拟器遇到降级会停止，HTTP 200 本身不能证明模型正常。对比两种模型时使用等价的新测试账号与固定样本，比较工具选择正确率、统计数字准确率、降级率与 P95。

## 第二轮再换向量模型

将 EMBEDDING_MODE 改为 compatible，设置 EMBEDDING_MODEL=text-embedding-v4。该模型提供[兼容文本向量接口](https://help.aliyun.com/zh/model-studio/text-embedding-synchronous-api)。当前两类客户端共用地址和密钥。

先单独把对话设回 mock 以固定工具选择。保存“数学考试”后，在新会话询问“你记得测验吗？”，同时加入无关样本。核对语义召回、暂停和删除后的表现。向量请求失败会回退到字面检索，需要确认记忆表的 space 已对应新模型，避免把字面命中当成语义召回。每次最多补算两条旧向量。0.55 是演示阈值，应根据正反例重新校准。

## 恢复本地演示

将 AGENT_MODE 和 EMBEDDING_MODE 都设为 mock，清空模型密钥并重新创建应用容器或重启本地进程。语音识别、语音合成和实体硬件本轮均无需准备。

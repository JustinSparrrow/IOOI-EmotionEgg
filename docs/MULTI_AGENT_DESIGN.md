# IOOI 情绪蛋 · Multi-Agent 多智能体协作专题设计文档

> **项目定位**：面向实时语音与边缘硬件的 **Orchestrator-Workers（有界编排器 + 多角色执行体）** 多智能体系统。  
> 本文档系统阐述为什么我们的《头脑特工队》多小人不是“单次 Prompt 演剧本”，以及多智能体在**路由、运行态隔离、群体防复读、Barge-In 中断、工具分工、前后台解耦**六大工程维度的具体实现。

---

## 一、设计范式选型：为何选 Orchestrator-Workers 而非自由聊天室？

在工业界落地 Multi-Agent 时，最常见的两种范式对比如下：

| 对比维度 | 自由自治多轮群聊（Autonomous Swarm） | **本项目采用：有界编排器 + 多执行体（Orchestrator-Workers）** |
| :--- | :--- | :--- |
| **控制流** | 模型自主决定聊多少轮、找谁聊 | 后端确定性状态机 + 动态路由，硬锁每轮最多 `<= 3` 棒 |
| **延迟与成本** | 容易陷入客套死循环，延迟 20s+、Token 不可控 | **首棒 SSE 秒推、边说边播**，单轮可控在 2~3 次轻量调用 |
| **中断能力** | 难以中途安全停止，易污染上下文 | 原生支持 **Barge-In Epoch 抢占**，秒停播且绝不污染记忆 |
| **硬件安全性** | 模型可能输出非法动作或越权写库 | 白名单硬护栏 + 前台严格只读工具 + 后台独立写记忆 Agent |

> 面向树莓派实体语音陪伴场景，用户容忍的首字响应时间极短、且随时可能插话，因此**可控、低延迟、可随时中断的 Orchestrator-Workers** 是最务实的生产级 Multi-Agent 架构。

---

## 二、为什么不是“单次 Prompt 角色扮演”？

很多初级项目把 5 个角色塞进同一个 Prompt，让模型一次性生成一段包含 3 句对白的剧本。本项目的 `DiscussionService` 与之存在 **5 个本质工程差异**：

| 维度 | 单次 Prompt 演剧本（Fake Multi-Agent） | **IOOI 情绪蛋 Multi-Agent 真实实现** | 代码位置 |
| :--- | :--- | :--- | :--- |
| **1. 推理次数与真实观测** | 仅调用 1 次 LLM，自导自演 | **独立执行 N 次 Agent 推理**；第 2/3 棒将前一位真实吐出的台词作为最新环境观测输入，实时承接或反驳 | [DiscussionService.java](../src/main/java/com/iooi/agent/council/DiscussionService.java) |
| **2. 独立采样超参** | 所有角色共用同一个 `temperature` | 运行时按角色动态覆盖 `ChatOptions.temperature`（如怕怕 `0.45` 严谨排雷、乐乐/怒怒 `0.85` 情绪张力强） | [SpringAiChatLlmGateway.java](../src/main/java/com/iooi/agent/llm/SpringAiChatLlmGateway.java) |
| **3. 差异化工具权限（Tool Scoping）** | 要么全挂浪费 Token，要么无工具 | 按需仅向主责 Agent 挂载只读工具，后续接力 Agent 屏蔽工具防重复查库；写记忆权限仅归属后台独立 Agent | [AgentReadOnlyTools.java](../src/main/java/com/iooi/agent/service/AgentReadOnlyTools.java) |
| **4. 独立物理执行器（具身表现）** | 只有纯文字区分 | 每个 Agent 独立绑定专属 LED 呼吸灯色、白名单动画资产与 `.spk.pt` 克隆声纹向量，在硬件端各自发光发声 | [AgentPersonaProfile.java](../src/main/java/com/iooi/agent/council/AgentPersonaProfile.java) |
| **5. 协调器硬锁与可中断性** | 无法中途打断，无法拦截复读 | 协调器在 Agent 之间插入 **2-gram 防复读重试硬锁** 与 **Barge-In Epoch 取消边界**，打断后剩余 Agent 零消耗 | [DiscussionGuardrails.java](../src/main/java/com/iooi/agent/council/DiscussionGuardrails.java) / [DiscussionEpochRegistry.java](../src/main/java/com/iooi/agent/council/DiscussionEpochRegistry.java) |

---

## 三、双层 Multi-Agent 拓扑：前台圆桌小人 + 后台记忆提炼 Agent

系统中实际协同运转着**两类职责彻底解耦的 Agent**：

```mermaid
flowchart LR
    USER["用户输入（语音 / 文本）"] --> ROUTER["协调器：SpeakerRouter<br/>点名别名 -> 情绪主责 -> 立场接力"]

    subgraph FrontCouncil["前台陪伴 Agent 群（实时低延迟 · 只读工具 · 温度 0.45~0.85）"]
        A1["第 1 棒主责 Agent<br/>例如：怕怕 (T=0.45)<br/>按需挂载只读历史/记忆工具"]
        LOCK["协调器硬锁：DiscussionGuardrails<br/>2-gram 复读检测 + Epoch 抢占校验"]
        A2["第 2 棒接力 Agent<br/>例如：乐乐 (T=0.85)<br/>读取前文视角反驳/补充"]
        A3["可选第 3 棒 Agent<br/>例如：忧忧 (T=0.65)<br/>温柔收尾交回话筒"]
    end

    subgraph BackAgent["后台异步 Agent（守护线程池 · 写权限 · 低温 0.20）"]
        MEM_AGENT["MemoryExtractionService<br/>外置 memory-extractor.txt<br/>隐私正则拒存 + pgvector 语义去重合并"]
    end

    ROUTER --> A1
    A1 -->|"SSE speaker_turn + audio"| USER
    A1 --> LOCK
    LOCK -->|"未被打断且无复读"| A2
    A2 -->|"SSE speaker_turn + audio"| USER
    A2 -->|"可选继续"| A3
    A2 -.->|"对话原子提交后异步触发"| MEM_AGENT
```

### 3.1 全项目 Agent / LLM 调用点代码地图

| 层级 | 调用位置 | 触发入口 | Prompt 来源 | 采样温度 | 工具权限 | 执行模式 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **前台 · 多小人圆桌群**（5+ 角色热更新） | [DiscussionService.java](../src/main/java/com/iooi/agent/council/DiscussionService.java) (`generateOneSpeakerTurn`) | `POST /api/agent/discussions/stream`<br/>`POST /api/agent/voice/stream` | `data/agents/base-rules.txt` + `personas/*.txt` | 按角色 `0.45~0.85`（复读纠偏 `+0.15`） | 仅第 1 棒按需挂只读工具 | SSE 逐棒流式 |
| **前台 · 单 Agent 极简陪伴** | [AgentTurnService.java](../src/main/java/com/iooi/agent/service/AgentTurnService.java) (`runInferencePipeline`) | `POST /api/agent/turns` | `prompts/companion-base.txt` + `strategies/*.txt` | 默认 `0.7` | 按需挂只读工具 | 同步 JSON |
| **后台 · 长期记忆提炼 Agent** | [MemoryExtractionService.java](../src/main/java/com/iooi/agent/service/MemoryExtractionService.java) (`extractCandidates`) | 正常对话原子落库后自动触发 | `prompts/memory-extractor.txt` | `0.2`（稳定结构化输出） | **专司记忆写库** + 隐私正则拦截 + 语义去重 | 独立守护线程异步 |

> 注：本地 `SenseVoice-Small`（ASR/声学情绪）、`CosyVoice2-0.5B`（音色克隆）与 `bge-small-zh-v1.5`（512 维文本向量）分别经由 `SpeechGateway` 与 `EmbeddingGateway` 调用，属于系统的**感知 / 表达 / 检索能力层**，并非决策型 Agent。

---

## 四、四大核心协调机制详解

### 1. 动态立场路由（`SpeakerRouter`）
不采用僵化的固定轮询，而是按三层优先级动态编排上场顺序：
1. **显式点名优先**：用户前端点选 `preferred_speaker` 或口语中命中角色别名（如“乐乐你先别劝我了”），该小人强制 1 号接招；
2. **情绪主责匹配**：未点名时根据 `SenseVoice-Small` 声学情绪或上报标签匹配 `primary_emotions` 主责角色（如 `fear` → 怕怕、`angry` → 怒怒）；
3. **差异化视角接力**：第 2~3 棒从主责角色的 `followup_ids` 邻接表中挑选不同立场的小人（例如怕怕排雷后由乐乐打气，怒怒吐槽后由忧忧接住委屈），天然制造“有来有往”的讨论张力。

### 2. 防“左脚踩右脚”复读硬锁（`DiscussionGuardrails`）
多角色串联最常见的问题是第 2 个小人变成“附和复读机”（例如第 1 棒刚说“先检查数据别慌”，第 2 棒又说“对呀先检查数据别慌”）。
- **程序级硬判定**：对候选台词与前序台词做中文字符 2-gram Jaccard 相似度检测 + 常见顺从套话前缀匹配；
- **自动纠偏重试**：一旦命中复读，编排器立刻拦截该草稿（不推给用户），注入 `【强纠偏提示】` 并将温度上浮 `+0.15` 重生成一次，把群体对话质量从“靠 Prompt 祈祷”升级为**确定性代码保障**。

### 3. Barge-In 随时插话与防记忆污染（`DiscussionEpochRegistry`）
- 每次新发言通过 `AgentSessionLeaseManager.preemptEpoch(...)` 原子递增会话代次 `epoch` 并刷新内存注册表；
- 旧流在**每一棒开始前、LLM 生成后、TTS 合成前、推送音频前**做四道 `isPreemptedOrDisconnected` 检查；
- **防记忆污染原则**：凡是在插话瞬间尚未推给用户的台词直接丢弃，绝不写入 `agent_messages`，仅将用户**真实已听到**的发言追加`（讨论被用户插话继续）`落库，保证下一轮话题连贯不精神分裂。

### 4. 前缀缓存友好的 Prompt 拼装策略
`DiscussionService.buildRoleSystemPrompt` 严格按**「静态共享底座 `base-rules.txt` → 角色专属人设 → 动态接力要求 → 本轮语义召回记忆」**的顺序拼装，使同一轮内多个 Agent 的前缀高度重合，最大化命中 DeepSeek 自动 Prompt Prefix Cache，兼顾多 Agent 质量与推理成本。

---

## 五、工具分工（Tool Scoping）的真实工程意义

在多智能体系统中，给不同 Agent 分配不同工具**不是为了制造“人为隔离数据的玄学限制”**，而是为了解决三个具体的工程问题：

1. **防 Token 膨胀与小模型注意力稀释**
   - 每个 `@Tool` 的 JSON Schema 都会占 ~100~200 Token；若把十几个工具同时塞给每一棒小人，既重复计费，又会显著增加轻量模型（如 `deepseek-flash`）选错工具或幻觉传参的概率。
2. **读写权限分离（安全最小权限原则）**
   - 本项目已落地的最佳实践：**前台 5 个陪伴小人严格只读**（仅允许调用 `query_recent_emotions` 与 `query_user_memories`），**数据库写权限全部收敛到后台独立的 `MemoryExtractionService` Agent**（配合隐私正则拒存与语义去重），杜绝用户通过 Prompt 注入诱导前台小人篡改或污染长期记忆库。
3. **从“性格分工”演进到“能力分工”的典型场景**
   - 共享同一套用户数据底座，但按角色职责挂载专属行动工具：
     - **怕怕（风险排雷）**：拆解待办检查清单、查询近期压力源；
     - **忧忧（深度共情）**：拉取近 7 天情绪趋势分析，识别连续低落周期；
     - **乐乐（正向激励）**：按正向情绪过滤检索过往高光成就记忆、触发欢快灯效/音乐；
     - **怒怒（情绪疏导）**：吐槽结束后触发 60 秒 4-7-8 深呼吸灯效倒计时。

---

## 六、零代码换主题与未来演进

- **零硬编码热更新**：所有角色定义（`data/agents/roster.yml`）、人设（`personas/*.txt`）、底线规则（`base-rules.txt`）与语音指令（`voice_prompts.json`）均已彻底外置，修改配置即可将《头脑特工队》一键切换为“面试官模拟团”“学习督促团”或“历史人物圆桌辩论”。
- **下一步演进预留**：
  1. **异构模型路由**：在 `AgentPersonaProfile` 中增加可选 `model` 字段，让严谨分析型角色走强推理模型（如 `deepseek-v4-pro`），日常陪伴型角色走极速模型（`deepseek-flash`）；
  2. **角色专属工具箱**：基于 Spring AI `@Tool` 按角色 ID 装配差异化只读/硬件执行工具。

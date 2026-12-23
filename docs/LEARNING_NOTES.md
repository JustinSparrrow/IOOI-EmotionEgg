# IOOI 情绪蛋（Java 版）待补课技术清单

> 记录重构过程中已经落地、但暂未逐行展开深讲的硬核工程知识点。先跑通完整产品品尝成果，以后随时点名任何一条都可以展开精讲！

## 待补课列表

1. **PostgreSQL 并发幂等写：`INSERT ... ON CONFLICT DO NOTHING` vs `try/catch` 唯一键异常**
   - 位置：`EmotionInteractionRepositoryImpl.java`、`EmotionService.java`
   - 核心问题：为什么在 PostgreSQL 的 `@Transactional` 里直接 `catch DataIntegrityViolationException` 会触发 `25P02: current transaction is aborted`？

2. **Spring Security 双认证过滤器链（`ROLE_USER` vs `ROLE_DEVICE`）**
   - 位置：`SecurityConfig.java`、`JwtAuthenticationFilter.java`、`DeviceAuthenticationFilter.java`
   - 核心问题：为什么过滤器不注册成 `@Component`？如何保证用户 JWT 和树莓派 `egg_` Token 双向绝不串权（401 vs 403）？

3. **会话租约 + Fencing Token（无长事务调大模型）**
   - 位置：`AgentSessionEntity.java`、`AgentSessionLeaseManager.java`
   - 核心问题：为什么绝对不能在 `@Transactional` 里调 DeepSeek？`lease_version` 如何防止超时慢请求覆盖新对话？

4. **合并型 Outbox 状态机 + PostgreSQL 部分索引（Partial Index）**
   - 位置：`V2__init_agent_and_report_tables.sql`、`DailyReportEntity.java`
   - 核心问题：`version` 与 `completed_version` 如何把一天 50 次写入合并为一次聚合，并在并发新事件到达时自动追平？

5. **Spring AI 2.x `ChatClient`、端口-适配器解耦（`LlmGateway`）与 Tool Calling 隐私审计**
   - 位置：`LlmGateway.java`、`SpringAiChatLlmGateway.java`、`LlmGatewayConfig.java`、`AgentReadOnlyTools.java`
   - 核心问题：Spring AI 底层怎么自动完成“模型请求调工具 → 后端执行 Java 方法 → 把结果喂回模型生成最终回复”？为什么 `userId` 必须由后端闭包绑定而不能让大模型传参？

6. **可靠性降级状态机与硬件白名单护栏**
   - 位置：`AgentRunEntity.java`、`HardwareAssetWhitelist.java`、`SafetyGuard.java`
   - 核心问题：当大模型超时、吐出非法 JSON 或触发高风险内容时，如何保证树莓派硬件永远不崩溃？

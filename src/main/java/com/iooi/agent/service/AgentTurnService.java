package com.iooi.agent.service;

import com.iooi.agent.dto.AgentTurnRequest;
import com.iooi.agent.dto.AgentTurnResponse;
import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.entity.AgentMessageEntity;
import com.iooi.agent.entity.AgentRunEntity;
import com.iooi.agent.entity.AgentToolCallEntity;
import com.iooi.agent.llm.DynamicPromptAssembler;
import com.iooi.agent.llm.HardwareAssetWhitelist;
import com.iooi.agent.llm.LlmGateway;
import com.iooi.agent.llm.LlmInvocationException;
import com.iooi.agent.llm.LlmProperties;
import com.iooi.agent.llm.LlmStructuredReply;
import com.iooi.agent.llm.LlmTurnRequest;
import com.iooi.agent.llm.LlmTurnRequest.HistoryMessage;
import com.iooi.agent.repository.AgentMessageRepository;
import com.iooi.agent.repository.AgentRunRepository;
import com.iooi.agent.repository.AgentToolCallRepository;
import com.iooi.agent.service.AgentSessionLeaseManager.LeaseToken;
import com.iooi.agent.service.AgentSessionLeaseManager.ToolAuditRecord;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.emotion.service.EmotionLabelNormalizer;
import com.iooi.emotion.service.EmotionService;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 陪伴对话核心编排服务（刻意不在顶层方法加 {@code @Transactional}，确保大模型推理期间零 DB 连接占用）。
 *
 * <p>完整主链路：
 * <ol>
 *   <li>先通过 {@link EmotionService} 原子幂等落库事件（若同 event_id 已完成过运行则直接幂等返旧结果）；</li>
 *   <li>通过 {@link AgentSessionLeaseManager#acquireLease} 短事务抢占会话租约并立即释放数据库连接；</li>
 *   <li>在无事务区依次执行：前置安全护栏 → 日限额检查 → 短期历史与长期记忆召回 → 动态 Prompt 组装 →
 *       按需挂载只读工具 → 调用 {@link LlmGateway}（异常自动落入降级状态机）；</li>
 *   <li>通过 {@link AgentSessionLeaseManager#commitRunWithFencing} 凭版本号原子回写结果并释放租约。</li>
 * </ol>
 */
@Service
public class AgentTurnService {

    public static final String REASON_QUOTA_EXCEEDED = "quota_exceeded";

    private static final Logger log = LoggerFactory.getLogger(AgentTurnService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final List<String> TOOL_TRIGGER_KEYWORDS = List.of(
            "最近", "这周", "之前", "上次", "记得", "历史", "趋势", "几天", "过去", "以前"
    );

    private final EmotionService emotionService;
    private final AgentSessionLeaseManager leaseManager;
    private final SafetyGuard safetyGuard;
    private final DynamicPromptAssembler promptAssembler;
    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;
    private final UserRepository userRepository;
    private final AgentRunRepository runRepository;
    private final AgentMessageRepository messageRepository;
    private final AgentToolCallRepository toolCallRepository;
    private final AgentMemoryService memoryService;
    private final MemoryExtractionService memoryExtractionService;
    private final EmotionInteractionRepository emotionRepository;

    public AgentTurnService(
            EmotionService emotionService,
            AgentSessionLeaseManager leaseManager,
            SafetyGuard safetyGuard,
            DynamicPromptAssembler promptAssembler,
            LlmGateway llmGateway,
            LlmProperties llmProperties,
            UserRepository userRepository,
            AgentRunRepository runRepository,
            AgentMessageRepository messageRepository,
            AgentToolCallRepository toolCallRepository,
            AgentMemoryService memoryService,
            MemoryExtractionService memoryExtractionService,
            EmotionInteractionRepository emotionRepository
    ) {
        this.emotionService = emotionService;
        this.leaseManager = leaseManager;
        this.safetyGuard = safetyGuard;
        this.promptAssembler = promptAssembler;
        this.llmGateway = llmGateway;
        this.llmProperties = llmProperties;
        this.userRepository = userRepository;
        this.runRepository = runRepository;
        this.messageRepository = messageRepository;
        this.toolCallRepository = toolCallRepository;
        this.memoryService = memoryService;
        this.memoryExtractionService = memoryExtractionService;
        this.emotionRepository = emotionRepository;
    }

    /**
     * 执行一轮硬件陪伴对话（切记：外层无事务，只在首尾短事务访问数据库）。
     */
    public AgentTurnResponse executeTurn(Long userId, Long deviceId, AgentTurnRequest req) {
        String sessionKey = req.sessionKey().trim();
        String userText = req.text().trim();
        if (sessionKey.isEmpty() || userText.isEmpty()) {
            throw ApiException.badRequest("session_key 和 text 不能为空");
        }
        String normalizedEmotion = EmotionLabelNormalizer.normalize(req.emotionLabel());

        // 1. 先落库情绪事件（天然具备断网重传幂等与 409 篡改检测）
        EmotionUploadResponse uploaded = emotionService.uploadInternal(
                userId, deviceId, req.toEmotionUploadRequest(), sessionKey
        );

        // 若为断网重传且该事件已经产出过对话运行记录，直接幂等返回，不重复消耗 LLM 额度
        if (uploaded.duplicate()) {
            Optional<AgentRunEntity> existingRun = runRepository.findByInteractionId(uploaded.id());
            if (existingRun.isPresent()) {
                List<AgentToolCallEntity> existingTools =
                        toolCallRepository.findByRunIdOrderByIdAsc(existingRun.get().getId());
                return AgentTurnResponse.fromToolEntities(existingRun.get(), existingTools);
            }
        }

        // 2. 短事务抢占会话租约（租期 = LLM 超时预算 + 5 秒缓冲），提交后立刻释放 DB 连接
        long leaseSeconds = Math.max(10L, llmProperties.timeoutSeconds() + 5L);
        LeaseToken lease = leaseManager.acquireLease(userId, deviceId, sessionKey, leaseSeconds);

        try {
            // 3. 无事务区执行推理编排（耗时再久也不占用数据库连接池）
            TurnExecutionResult execution = runInferencePipeline(
                    userId, deviceId, lease.sessionId(), uploaded.id(), userText, normalizedEmotion
            );

            // 4. 短事务凭 Fencing Token 回写运行审计、短期消息与工具耗时，并释放租约
            AgentRunEntity savedRun = leaseManager.commitRunWithFencing(
                    lease, execution.runEntity(), userText, execution.toolAudits()
            );
            // 正常完成且非安全护栏/限额拦截时，异步提炼长期记忆（不增加主链路耗时）
            if (AgentRunEntity.STATUS_COMPLETED.equals(savedRun.getStatus())) {
                memoryExtractionService.extractAsync(
                        userId, uploaded.id(), userText, normalizedEmotion, savedRun.getReply()
                );
            }
            return AgentTurnResponse.fromAuditRecords(savedRun, execution.toolAudits());
        } catch (RuntimeException ex) {
            // 若在推理或回写阶段抛异常，尝试按版本号安全释放租约
            leaseManager.releaseLeaseQuietly(lease);
            throw ex;
        }
    }

    /**
     * 查询某次 Agent 运行审计详情（用户 JWT 调用，强制绑定 userId 防越权）。
     */
    @Transactional(readOnly = true)
    public AgentTurnResponse getRunAudit(Long userId, Long runId) {
        AgentRunEntity run = runRepository.findByIdAndUserId(runId, userId)
                .orElseThrow(() -> ApiException.notFound("运行记录不存在"));
        List<AgentToolCallEntity> tools = toolCallRepository.findByRunIdOrderByIdAsc(run.getId());
        return AgentTurnResponse.fromToolEntities(run, tools);
    }

    /**
     * 无事务推理核心管道：安全护栏 → 日限额检查 → 上下文召回 → 动态 Prompt → LLM 调用与优雅降级。
     */
    private TurnExecutionResult runInferencePipeline(
            Long userId,
            Long deviceId,
            Long sessionId,
            Long interactionId,
            String userText,
            String normalizedEmotion
    ) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        // Step A: 前置安全护栏（毫秒级短路，不调用外部大模型）
        Optional<LlmStructuredReply> safetyHit = safetyGuard.checkHighRisk(userText);
        if (safetyHit.isPresent()) {
            LlmStructuredReply safe = safetyHit.get();
            AgentRunEntity run = AgentRunEntity.degraded(
                    sessionId, interactionId, userId, deviceId,
                    SafetyGuard.REASON_SAFETY_GUARD, 1,
                    safe.reply(), safe.persona(), safe.tone(), safe.assetId(), now
            );
            return new TurnExecutionResult(run, List.of());
        }

        // Step B: 应用层每用户每日对话轮次上限保护（防树莓派异常循环刷爆余额）
        if (isDailyQuotaExceeded(userId)) {
            AgentRunEntity run = AgentRunEntity.degraded(
                    sessionId, interactionId, userId, deviceId,
                    REASON_QUOTA_EXCEEDED, 1,
                    "今天我们已经聊了好多啦，情绪蛋需要稍微充会儿电休息一下，明天继续元气满满陪你哦～",
                    "gentle_egg", "calm", HardwareAssetWhitelist.ANIM_SOFT_GLOW, now
            );
            return new TurnExecutionResult(run, List.of());
        }

        // Step C: 读取隐私开关、短期历史与长期记忆
        boolean memoryPaused = userRepository.findById(userId)
                .map(UserEntity::isMemoryPaused)
                .orElse(false);

        List<HistoryMessage> history = loadRecentHistory(sessionId);
        List<String> memories = memoryPaused
                ? List.of()
                : memoryService.recallForDialogue(userId, userText, 5)
                        .stream()
                        .map(MemorySearchItemResponse::content)
                        .toList();

        // Step D: 按需决定本轮是否挂载只读工具（日常闲聊不挂工具，节省 Token 与延迟）
        boolean mountTools = shouldMountTools(userText);
        List<String> toolNames = mountTools
                ? List.of(AgentReadOnlyTools.TOOL_RECENT_EMOTIONS, AgentReadOnlyTools.TOOL_USER_MEMORIES)
                : List.of();
        AgentReadOnlyTools toolsObj = mountTools
                ? new AgentReadOnlyTools(userId, memoryPaused, emotionRepository, memoryService)
                : null;

        // Step E: 从外部模板文件动态组装 System Prompt
        String systemPrompt = promptAssembler.assembleSystemPrompt(
                normalizedEmotion, memoryPaused, memories, toolNames
        );
        LlmTurnRequest llmRequest = new LlmTurnRequest(
                systemPrompt,
                userText,
                normalizedEmotion,
                history,
                toolsObj == null ? List.of() : List.of(toolsObj)
        );

        // Step F: 调用协议无关的 LlmGateway；任意超时/格式错/上游故障统一落入优雅降级，绝不让树莓派黑屏
        try {
            LlmStructuredReply reply = llmGateway.generateCompanionReply(llmRequest);
            List<ToolAuditRecord> audits = toolsObj == null ? List.of() : toolsObj.getAuditRecords();
            String safeAsset = HardwareAssetWhitelist.sanitizeOrFallback(reply.assetId(), normalizedEmotion);
            int steps = 1 + audits.size();

            AgentRunEntity run = AgentRunEntity.completed(
                    sessionId, interactionId, userId, deviceId,
                    steps, reply.reply(), reply.persona(), reply.tone(), safeAsset, now
            );
            return new TurnExecutionResult(run, audits);
        } catch (LlmInvocationException ex) {
            log.warn("LLM invocation degraded (provider={}, reason={}): {}",
                    llmGateway.providerName(), ex.getReason(), ex.getMessage());
            List<ToolAuditRecord> audits = toolsObj == null ? List.of() : toolsObj.getAuditRecords();
            AgentRunEntity degraded = AgentRunEntity.degraded(
                    sessionId, interactionId, userId, deviceId,
                    ex.getReason(), 1 + audits.size(),
                    buildGracefulFallbackReply(normalizedEmotion),
                    "gentle_egg", "calm",
                    HardwareAssetWhitelist.safeAssetForEmotion(normalizedEmotion),
                    now
            );
            return new TurnExecutionResult(degraded, audits);
        }
    }

    private boolean isDailyQuotaExceeded(Long userId) {
        int limit = llmProperties.dailyTurnLimit();
        if (limit <= 0) {
            return false;
        }
        LocalDate today = LocalDate.now(SHANGHAI);
        OffsetDateTime start = today.atStartOfDay(SHANGHAI).toOffsetDateTime();
        OffsetDateTime end = today.plusDays(1).atStartOfDay(SHANGHAI).toOffsetDateTime();
        return runRepository.countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(userId, start, end) >= limit;
    }

    private List<HistoryMessage> loadRecentHistory(Long sessionId) {
        List<AgentMessageEntity> recentDesc =
                new ArrayList<>(messageRepository.findTop6BySessionIdOrderByCreatedAtDescIdDesc(sessionId));
        Collections.reverse(recentDesc);
        return recentDesc.stream()
                .map(m -> new HistoryMessage(m.getRole(), m.getContent()))
                .toList();
    }

    private boolean shouldMountTools(String userText) {
        for (String keyword : TOOL_TRIGGER_KEYWORDS) {
            if (userText.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String buildGracefulFallbackReply(String emotionLabel) {
        return switch (emotionLabel) {
            case "happy" -> "听到你开心我也跟着元气满满！刚才网络有点小卡顿，但我一直都在听你说哦～";
            case "sad", "fear" -> "抱抱你，刚才信号有点小波动，不过我一直都在你身边安静陪着你。";
            case "angry" -> "深呼吸一下～刚才我稍微走神了一秒，想倾诉的话继续跟我说吧。";
            default -> "我听到啦！刚才信号稍微有点小波动，不过情绪蛋一直都在陪着你哦～";
        };
    }

    private record TurnExecutionResult(
            AgentRunEntity runEntity,
            List<ToolAuditRecord> toolAudits
    ) {}
}

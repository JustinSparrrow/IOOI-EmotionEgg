package com.iooi.agent.council;

import com.iooi.agent.dto.AgentTurnResponse.ToolCallItem;
import com.iooi.agent.dto.DiscussionStreamEvents.AsrResultEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.DiscussionDoneEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.DiscussionInterruptedEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.MemoriesRecalledEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.SessionStartedEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.SpeakerAudioEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.SpeakerTurnEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.SpeakerTurnEvent.VoiceCue;
import com.iooi.agent.dto.DiscussionStreamRequest;
import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.entity.AgentMessageEntity;
import com.iooi.agent.entity.AgentRunEntity;
import com.iooi.agent.llm.HardwareAssetWhitelist;
import com.iooi.agent.llm.LlmGateway;
import com.iooi.agent.llm.LlmInvocationException;
import com.iooi.agent.llm.LlmProperties;
import com.iooi.agent.llm.LlmStructuredReply;
import com.iooi.agent.llm.LlmTurnRequest;
import com.iooi.agent.llm.LlmTurnRequest.HistoryMessage;
import com.iooi.agent.repository.AgentMessageRepository;
import com.iooi.agent.repository.AgentRunRepository;
import com.iooi.agent.service.AgentMemoryService;
import com.iooi.agent.service.AgentReadOnlyTools;
import com.iooi.agent.service.AgentSessionLeaseManager;
import com.iooi.agent.service.AgentSessionLeaseManager.LeaseToken;
import com.iooi.agent.service.AgentSessionLeaseManager.ToolAuditRecord;
import com.iooi.agent.service.AgentTurnService;
import com.iooi.agent.service.MemoryExtractionService;
import com.iooi.agent.service.SafetyGuard;
import com.iooi.agent.speech.SpeechGateway;
import com.iooi.agent.speech.SpeechGateway.SynthesizedAudio;
import com.iooi.agent.speech.SpeechGateway.TranscriptionResult;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.emotion.service.EmotionLabelNormalizer;
import com.iooi.emotion.service.EmotionService;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.io.IOException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 《头脑特工队》式多智能体逐条接力讨论引擎（支持 SSE 实时流式推送与 Barge-In 语音随时打断）。
 *
 * <p>核心工程亮点：
 * <ul>
 *   <li><b>无生硬主脑总结</b>：2~3 位不同立场的小人你一言我一语接力说完后，自然把话筒交回用户；</li>
 *   <li><b>Barge-In 随时打断 + 话题连贯</b>：用户插话时立即递增会话 {@code epoch} 抢占中止旧流，
 *       只把用户“确实已听到”的小人发言写入对话流，下一代次无缝衔接用户的补充细节；</li>
 *   <li><b>三道程序级确定性硬锁</b>：步数硬上限 + 硬件白名单 + 2-gram 防“左脚踩右脚”复读拦截重试。</li>
 * </ul>
 */
@Service
public class DiscussionService {

    private static final Logger log = LoggerFactory.getLogger(DiscussionService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long SSE_TIMEOUT_MS = 90_000L;
    private static final List<String> TOOL_TRIGGER_KEYWORDS = List.of(
            "最近", "这周", "之前", "上次", "记得", "历史", "趋势", "几天", "过去", "以前"
    );

    private final EmotionService emotionService;
    private final AgentSessionLeaseManager leaseManager;
    private final DiscussionEpochRegistry epochRegistry;
    private final AgentRosterLoader rosterLoader;
    private final SpeakerRouter speakerRouter;
    private final DiscussionGuardrails guardrails;
    private final SafetyGuard safetyGuard;
    private final LlmGateway llmGateway;
    private final SpeechGateway speechGateway;
    private final LlmProperties llmProperties;
    private final UserRepository userRepository;
    private final AgentRunRepository runRepository;
    private final AgentMessageRepository messageRepository;
    private final AgentMemoryService memoryService;
    private final MemoryExtractionService memoryExtractionService;
    private final EmotionInteractionRepository emotionRepository;

    // 独立异步线程池执行 SSE 讨论流，避免阻塞 Tomcat HTTP 接收线程
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool();

    public DiscussionService(
            EmotionService emotionService,
            AgentSessionLeaseManager leaseManager,
            DiscussionEpochRegistry epochRegistry,
            AgentRosterLoader rosterLoader,
            SpeakerRouter speakerRouter,
            DiscussionGuardrails guardrails,
            SafetyGuard safetyGuard,
            LlmGateway llmGateway,
            SpeechGateway speechGateway,
            LlmProperties llmProperties,
            UserRepository userRepository,
            AgentRunRepository runRepository,
            AgentMessageRepository messageRepository,
            AgentMemoryService memoryService,
            MemoryExtractionService memoryExtractionService,
            EmotionInteractionRepository emotionRepository
    ) {
        this.emotionService = emotionService;
        this.leaseManager = leaseManager;
        this.epochRegistry = epochRegistry;
        this.rosterLoader = rosterLoader;
        this.speakerRouter = speakerRouter;
        this.guardrails = guardrails;
        this.safetyGuard = safetyGuard;
        this.llmGateway = llmGateway;
        this.speechGateway = speechGateway;
        this.llmProperties = llmProperties;
        this.userRepository = userRepository;
        this.runRepository = runRepository;
        this.messageRepository = messageRepository;
        this.memoryService = memoryService;
        this.memoryExtractionService = memoryExtractionService;
        this.emotionRepository = emotionRepository;
    }

    /**
     * 打开一条 SSE 讨论流：先同步完成参数校验、事件落库与 Epoch 抢占，再异步逐条推送小人发言。
     */
    public SseEmitter startDiscussionStream(Long userId, Long deviceId, DiscussionStreamRequest req) {
        String sessionKey = req.sessionKey().trim();
        String userText = req.text().trim();
        if (sessionKey.isEmpty() || userText.isEmpty()) {
            throw ApiException.badRequest("session_key 和 text 不能为空");
        }
        String normalizedEmotion = EmotionLabelNormalizer.normalize(req.emotionLabel());

        // 1. 先原子幂等落库情绪事件（复用 Step 1.5 + Outbox 脏标记）
        EmotionUploadResponse uploaded = emotionService.uploadInternal(
                userId, deviceId, req.toEmotionUploadRequest(), sessionKey
        );

        // 2. 抢占新 Epoch（若上一轮小人还在说，立刻推进代次触发旧流优雅取消！）
        long leaseSeconds = Math.max(20L, llmProperties.timeoutSeconds() * 3L);
        LeaseToken lease = leaseManager.preemptEpoch(userId, deviceId, sessionKey, leaseSeconds);
        epochRegistry.advance(lease.sessionId(), lease.leaseVersion());

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean clientDisconnected = new AtomicBoolean(false);
        emitter.onCompletion(() -> clientDisconnected.set(true));
        emitter.onTimeout(() -> clientDisconnected.set(true));
        emitter.onError(ex -> clientDisconnected.set(true));

        streamExecutor.submit(() -> {
            try {
                executeDiscussionPipeline(
                        userId, deviceId, lease, uploaded.id(), userText, normalizedEmotion, req,
                        clientDisconnected,
                        (eventName, payload) -> sendEventQuietly(emitter, eventName, payload, clientDisconnected)
                );
                if (!clientDisconnected.get()) {
                    emitter.complete();
                }
            } catch (Exception ex) {
                log.error("Discussion stream failed unexpectedly (sessionId={}, epoch={})",
                        lease.sessionId(), lease.leaseVersion(), ex);
                leaseManager.releaseLeaseQuietly(lease);
                if (!clientDisconnected.get()) {
                    emitter.completeWithError(ex);
                }
            }
        });

        return emitter;
    }

    /**
     * 全链路语音交互 SSE 入口（树莓派/网页传短音频 → ASR + 声学情绪识别 → 多小人接力讨论 + 逐条语音合成下发）。
     */
    public SseEmitter startVoiceDiscussionStream(
            Long userId,
            Long deviceId,
            byte[] audioBytes,
            String filename,
            String contentType,
            String sessionKey,
            String preferredSpeaker,
            Integer maxSpeakers,
            Long interruptedEpoch
    ) {
        String cleanSession = (sessionKey == null || sessionKey.isBlank()) ? "sess-voice-default" : sessionKey.trim();
        // 1. 先做语音转文字 + 声学情绪识别（SenseVoice-Small 等合一模型）
        TranscriptionResult asr = speechGateway.transcribeAndDetectEmotion(audioBytes, filename, contentType);
        String eventId = "voice-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6);
        DiscussionStreamRequest req = new DiscussionStreamRequest(
                cleanSession,
                eventId,
                OffsetDateTime.now(SHANGHAI),
                asr.text(),
                asr.emotionLabel(),
                preferredSpeaker,
                maxSpeakers,
                interruptedEpoch,
                "wifi",
                true
        );

        EmotionUploadResponse uploaded = emotionService.uploadInternal(
                userId, deviceId, req.toEmotionUploadRequest(), cleanSession
        );
        long leaseSeconds = Math.max(25L, llmProperties.timeoutSeconds() * 3L);
        LeaseToken lease = leaseManager.preemptEpoch(userId, deviceId, cleanSession, leaseSeconds);
        epochRegistry.advance(lease.sessionId(), lease.leaseVersion());

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean clientDisconnected = new AtomicBoolean(false);
        emitter.onCompletion(() -> clientDisconnected.set(true));
        emitter.onTimeout(() -> clientDisconnected.set(true));
        emitter.onError(ex -> clientDisconnected.set(true));

        streamExecutor.submit(() -> {
            try {
                // 第一时间推 asr_result，让前端/树莓派立刻显示识别文字与声学情绪
                sendEventQuietly(emitter, "asr_result", new AsrResultEvent(
                        asr.text(), asr.emotionLabel(), asr.confidence(), asr.engine()
                ), clientDisconnected);

                executeDiscussionPipeline(
                        userId, deviceId, lease, uploaded.id(), asr.text(), asr.emotionLabel(), req,
                        clientDisconnected,
                        (eventName, payload) -> sendEventQuietly(emitter, eventName, payload, clientDisconnected)
                );
                if (!clientDisconnected.get()) {
                    emitter.complete();
                }
            } catch (Exception ex) {
                log.error("Voice discussion stream failed (sessionId={}, epoch={})",
                        lease.sessionId(), lease.leaseVersion(), ex);
                leaseManager.releaseLeaseQuietly(lease);
                if (!clientDisconnected.get()) {
                    emitter.completeWithError(ex);
                }
            }
        });
        return emitter;
    }

    /**
     * 核心逐条接力执行管道（包级可见，方便单元测试直接同步验证完整状态流转，无需线程等待）。
     */
    void executeDiscussionPipeline(
            Long userId,
            Long deviceId,
            LeaseToken lease,
            Long interactionId,
            String userText,
            String normalizedEmotion,
            DiscussionStreamRequest req,
            AtomicBoolean clientDisconnected,
            BiConsumer<String, Object> eventSink
    ) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        List<AgentPersonaProfile> lineup = speakerRouter.planSpeakers(
                userText, normalizedEmotion, req.preferredSpeaker(), req.maxSpeakers()
        );

        // 推送 session_started，让树莓派/网页立刻得知本次代次与上场小人顺序
        eventSink.accept("session_started", new SessionStartedEvent(
                lease.leaseVersion(),
                lease.sessionId(),
                interactionId,
                lineup.stream().map(AgentPersonaProfile::id).toList()
        ));

        // 前置安全护栏：命中高风险词直接短路返回专业安抚，不调大模型
        Optional<LlmStructuredReply> safetyHit = safetyGuard.checkHighRisk(userText);
        if (safetyHit.isPresent()) {
            AgentPersonaProfile comfortRole = lineup.get(0);
            LlmStructuredReply safe = safetyHit.get();
            SpeakerTurnEvent turn = new SpeakerTurnEvent(
                    lease.leaseVersion(), 0, comfortRole.id(), comfortRole.name(),
                    safe.reply(), safe.tone(), safe.assetId(), comfortRole.ledColor(),
                    VoiceCue.from(comfortRole.voice()), true, SafetyGuard.REASON_SAFETY_GUARD
            );
            eventSink.accept("speaker_turn", turn);
            AgentRunEntity run = AgentRunEntity.degraded(
                    lease.sessionId(), interactionId, userId, deviceId,
                    SafetyGuard.REASON_SAFETY_GUARD, 1,
                    safe.reply(), comfortRole.id(), safe.tone(), safe.assetId(), now
            );
            AgentRunEntity saved = leaseManager.commitDiscussionWithFencing(
                    lease, run, userText,
                    List.of("[" + comfortRole.name() + "] " + safe.reply()),
                    List.of(), true
            );
            eventSink.accept("discussion_done", new DiscussionDoneEvent(
                    lease.leaseVersion(), saved == null ? null : saved.getId(),
                    AgentRunEntity.STATUS_DEGRADED, SafetyGuard.REASON_SAFETY_GUARD, 1, List.of()
            ));
            return;
        }

        // 每用户每日对话轮次上限保护
        if (isDailyQuotaExceeded(userId)) {
            AgentPersonaProfile lead = lineup.get(0);
            String quotaMsg = "今天咱们已经聊了好多啦，小人们先充会儿电休息一下，明天继续陪你讨论呀～";
            SpeakerTurnEvent turn = new SpeakerTurnEvent(
                    lease.leaseVersion(), 0, lead.id(), lead.name(),
                    quotaMsg, "calm", HardwareAssetWhitelist.ANIM_SOFT_GLOW, lead.ledColor(),
                    VoiceCue.from(lead.voice()), true, AgentTurnService.REASON_QUOTA_EXCEEDED
            );
            eventSink.accept("speaker_turn", turn);
            AgentRunEntity run = AgentRunEntity.degraded(
                    lease.sessionId(), interactionId, userId, deviceId,
                    AgentTurnService.REASON_QUOTA_EXCEEDED, 1,
                    quotaMsg, lead.id(), "calm", HardwareAssetWhitelist.ANIM_SOFT_GLOW, now
            );
            AgentRunEntity saved = leaseManager.commitDiscussionWithFencing(
                    lease, run, userText,
                    List.of("[" + lead.name() + "] " + quotaMsg),
                    List.of(), true
            );
            eventSink.accept("discussion_done", new DiscussionDoneEvent(
                    lease.leaseVersion(), saved == null ? null : saved.getId(),
                    AgentRunEntity.STATUS_DEGRADED, AgentTurnService.REASON_QUOTA_EXCEEDED, 1, List.of()
            ));
            return;
        }

        // 读取隐私开关、连续对话历史（保留用户此前补充的话与已听过的小人发言）与 pgvector 语义召回记忆
        boolean memoryPaused = userRepository.findById(userId)
                .map(UserEntity::isMemoryPaused)
                .orElse(false);
        List<HistoryMessage> baseHistory = loadRecentHistory(lease.sessionId());
        List<MemorySearchItemResponse> recalledMemories = memoryPaused
                ? List.of()
                : memoryService.recallForDialogue(userId, userText, 5);
        if (!recalledMemories.isEmpty()) {
            eventSink.accept("memories_recalled", new MemoriesRecalledEvent(lease.leaseVersion(), recalledMemories));
        }
        List<String> activeMemories = recalledMemories.stream()
                .map(MemorySearchItemResponse::content)
                .toList();

        boolean mountTools = shouldMountTools(userText);
        AgentReadOnlyTools toolsObj = mountTools
                ? new AgentReadOnlyTools(userId, memoryPaused, emotionRepository, memoryService)
                : null;

        List<SpeakerTurnEvent> spokenTurns = new ArrayList<>();
        List<String> spokenPlainReplies = new ArrayList<>();
        List<String> taggedMessages = new ArrayList<>();
        boolean anyDegraded = false;
        String degradedReason = "";
        boolean interrupted = false;

        // 逐位小人接力发言：后一位能看见前一位刚说的话，同时随时响应 Barge-In 抢占取消
        for (int idx = 0; idx < lineup.size(); idx++) {
            if (isPreemptedOrDisconnected(lease, clientDisconnected)) {
                interrupted = true;
                break;
            }

            AgentPersonaProfile role = lineup.get(idx);
            SpeakerTurnEvent turn = generateOneSpeakerTurn(
                    role, idx, lease.leaseVersion(), userText, normalizedEmotion,
                    memoryPaused, activeMemories, baseHistory,
                    spokenTurns, spokenPlainReplies,
                    idx == 0 ? toolsObj : null
            );

            // 生成完毕再次检查：若生成期间已被用户新插话抢占，立刻丢弃未说出口的内容，绝不污染记忆！
            if (isPreemptedOrDisconnected(lease, clientDisconnected)) {
                interrupted = true;
                break;
            }

            if (turn.degraded()) {
                anyDegraded = true;
                degradedReason = turn.reason();
            }

            spokenTurns.add(turn);
            spokenPlainReplies.add(turn.text());
            taggedMessages.add("[" + role.name() + "] " + turn.text());
            eventSink.accept("speaker_turn", turn);

            // 若开启语音合成（enable_tts=true），紧接着合成该小人专属音色并通过 speaker_audio 推送
            if (req.isTtsEnabled() && !isPreemptedOrDisconnected(lease, clientDisconnected)) {
                Optional<SynthesizedAudio> audioOpt = speechGateway.synthesize(
                        turn.text(), role.voice(), normalizedEmotion, turn.tone()
                );
                if (audioOpt.isPresent() && !isPreemptedOrDisconnected(lease, clientDisconnected)) {
                    SynthesizedAudio audio = audioOpt.get();
                    eventSink.accept("speaker_audio", new SpeakerAudioEvent(
                            lease.leaseVersion(),
                            idx,
                            role.id(),
                            audio.contentType(),
                            Base64.getEncoder().encodeToString(audio.audioBytes()),
                            audio.engine()
                    ));
                }
            }
        }

        List<ToolAuditRecord> toolAudits = toolsObj == null ? List.of() : toolsObj.getAuditRecords();

        if (interrupted) {
            // 中途被打断：若已有小人说完话，将用户原话与“确实说出口的部分”追加标记存入历史，保证下一代次不丢主题
            if (!taggedMessages.isEmpty()) {
                int lastIdx = taggedMessages.size() - 1;
                taggedMessages.set(lastIdx, taggedMessages.get(lastIdx) + "（讨论被用户插话继续）");
                SpeakerTurnEvent lastSpoken = spokenTurns.get(spokenTurns.size() - 1);
                AgentRunEntity partialRun = AgentRunEntity.degraded(
                        lease.sessionId(), interactionId, userId, deviceId,
                        "interrupted", spokenTurns.size(),
                        String.join("\n", taggedMessages),
                        lastSpoken.speakerId(), lastSpoken.tone(), lastSpoken.assetId(), now
                );
                // 已经被新代次抢占，此处不再释放新代次的 lease，仅保存本轮已说出口的历史供新代次延续话题
                leaseManager.commitDiscussionWithFencing(
                        lease, partialRun, userText, taggedMessages, toolAudits, false
                );
            }
            eventSink.accept("discussion_interrupted", new DiscussionInterruptedEvent(
                    lease.leaseVersion(),
                    epochRegistry.currentEpoch(lease.sessionId()),
                    spokenTurns.size()
            ));
            return;
        }

        // 正常完成整轮接力，凭 Fencing Token 原子落库并释放租约
        SpeakerTurnEvent lastTurn = spokenTurns.get(spokenTurns.size() - 1);
        String combinedReply = String.join("\n", taggedMessages);
        int steps = spokenTurns.size() + toolAudits.size();
        AgentRunEntity finalRun = anyDegraded
                ? AgentRunEntity.degraded(
                        lease.sessionId(), interactionId, userId, deviceId,
                        degradedReason, steps, combinedReply,
                        lastTurn.speakerId(), lastTurn.tone(), lastTurn.assetId(), now)
                : AgentRunEntity.completed(
                        lease.sessionId(), interactionId, userId, deviceId,
                        steps, combinedReply,
                        lastTurn.speakerId(), lastTurn.tone(), lastTurn.assetId(), now);

        AgentRunEntity saved = leaseManager.commitDiscussionWithFencing(
                lease, finalRun, userText, taggedMessages, toolAudits, true
        );
        // 正常落库后异步触发后台长期记忆提炼与语义去重（不阻塞 SSE 结束事件）
        if (!memoryPaused) {
            memoryExtractionService.extractAsync(userId, interactionId, userText, normalizedEmotion, combinedReply);
        }
        List<ToolCallItem> toolItems = toolAudits.stream()
                .map(a -> new ToolCallItem(a.name(), a.status(), a.durationMs()))
                .toList();

        eventSink.accept("discussion_done", new DiscussionDoneEvent(
                lease.leaseVersion(),
                saved == null ? null : saved.getId(),
                finalRun.getStatus(),
                finalRun.getReason(),
                steps,
                toolItems
        ));
    }

    /**
     * 为单一位小人组装专属 Prompt、按角色覆盖 temperature 调用 LlmGateway，并执行防复读代码硬锁。
     */
    private SpeakerTurnEvent generateOneSpeakerTurn(
            AgentPersonaProfile role,
            int turnIndex,
            long epoch,
            String userText,
            String normalizedEmotion,
            boolean memoryPaused,
            List<String> activeMemories,
            List<HistoryMessage> baseHistory,
            List<SpeakerTurnEvent> previousTurns,
            List<String> previousPlainReplies,
            AgentReadOnlyTools toolsObj
    ) {
        // Stub 零成本模式：直接产出高区分度的多小人互动台词，无需 API Key 也能体验真正接话茬！
        if ("stub".equals(llmGateway.providerName())) {
            String stubLine = buildStubRoleReply(role, turnIndex, userText, previousTurns);
            return new SpeakerTurnEvent(
                    epoch, turnIndex, role.id(), role.name(),
                    guardrails.enforceSpokenLength(stubLine),
                    role.tone(), role.defaultAsset(), role.ledColor(),
                    VoiceCue.from(role.voice()), false, ""
            );
        }

        String systemPrompt = buildRoleSystemPrompt(role, turnIndex, memoryPaused, activeMemories, toolsObj != null, false);
        String turnUserInput = buildTurnUserInput(userText, previousTurns);

        try {
            LlmStructuredReply reply = llmGateway.generateCompanionReply(new LlmTurnRequest(
                    systemPrompt, turnUserInput, normalizedEmotion, baseHistory,
                    toolsObj == null ? List.of() : List.of(toolsObj),
                    role.temperature()
            ));

            String candidateText = guardrails.enforceSpokenLength(reply.reply());

            // 程序级硬锁：检测后一位小人是否落入「左脚踩右脚 / 复读机」陷阱，命中则追加强对比指令重生成一次
            if (turnIndex > 0 && guardrails.isRepetitiveOrSycophantic(previousPlainReplies, candidateText)) {
                log.info("Detected repetitive reply from role={}, retrying once with contrast reinforcement", role.id());
                String reinforcedPrompt = buildRoleSystemPrompt(role, turnIndex, memoryPaused, activeMemories, false, true);
                LlmStructuredReply retried = llmGateway.generateCompanionReply(new LlmTurnRequest(
                        reinforcedPrompt, turnUserInput, normalizedEmotion, baseHistory,
                        List.of(),
                        Math.min(1.1, role.temperature() + 0.15)
                ));
                candidateText = guardrails.enforceSpokenLength(retried.reply());
                if (guardrails.isRepetitiveOrSycophantic(previousPlainReplies, candidateText)) {
                    candidateText = buildStubRoleReply(role, turnIndex, userText, previousTurns);
                }
                reply = retried;
            }

            String safeAsset = HardwareAssetWhitelist.isAllowed(reply.assetId())
                    ? reply.assetId().trim()
                    : role.defaultAsset();
            String tone = (reply.tone() == null || reply.tone().isBlank()) ? role.tone() : reply.tone().trim();

            return new SpeakerTurnEvent(
                    epoch, turnIndex, role.id(), role.name(),
                    candidateText, tone, safeAsset, role.ledColor(),
                    VoiceCue.from(role.voice()), false, ""
            );
        } catch (LlmInvocationException ex) {
            log.warn("Discussion speaker degraded (role={}, reason={}): {}", role.id(), ex.getReason(), ex.getMessage());
            String fallback = buildStubRoleReply(role, turnIndex, userText, previousTurns);
            return new SpeakerTurnEvent(
                    epoch, turnIndex, role.id(), role.name(),
                    guardrails.enforceSpokenLength(fallback),
                    role.tone(), role.defaultAsset(), role.ledColor(),
                    VoiceCue.from(role.voice()), true, ex.getReason()
            );
        }
    }

    /**
     * 拼装单个角色的 System Prompt（共享固定底座放在最前以命中 DeepSeek 自动前缀缓存！）。
     */
    private String buildRoleSystemPrompt(
            AgentPersonaProfile role,
            int turnIndex,
            boolean memoryPaused,
            List<String> memories,
            boolean withTools,
            boolean reinforceContrast
    ) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append(rosterLoader.getRenderedBaseRules()).append("\n\n");
        sb.append("【你的专属角色设定】\n").append(role.personaPrompt()).append("\n\n");

        if (turnIndex > 0) {
            sb.append("【接力要求】你是本轮第 ").append(turnIndex + 1)
                    .append(" 位发言人，必须直接承接或温和反驳前一位小人的观点，给出你的独特视角，禁止复读。\n\n");
        }
        if (reinforceContrast) {
            sb.append("【强纠偏提示】上一版草稿与前面小人太像了！请彻底换一个切入点，直接用你自己的性格口吻反驳或提出全新视角。\n\n");
        }
        if (!memoryPaused && !memories.isEmpty()) {
            sb.append("【关于用户的长期记忆】\n");
            for (String m : memories) {
                sb.append("- ").append(m).append("\n");
            }
            sb.append("\n");
        }
        if (withTools) {
            sb.append("【可用只读工具】可按需调用 query_recent_emotions 或 query_user_memories 核对真实历史记录。\n");
        }
        return sb.toString().trim();
    }

    private String buildTurnUserInput(String userText, List<SpeakerTurnEvent> previousTurns) {
        if (previousTurns.isEmpty()) {
            return "用户刚刚说：" + userText;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("用户刚刚说：").append(userText).append("\n\n本轮前面小人刚刚发表的看法：\n");
        for (SpeakerTurnEvent prev : previousTurns) {
            sb.append("- ").append(prev.speakerName()).append("：").append(prev.text()).append("\n");
        }
        sb.append("\n现在轮到你自然接话（1~2句口语，不超过55字）：");
        return sb.toString();
    }

    /**
     * 本地零成本 Stub / 异常降级时的角色差异化台词（确保即使没配 API Key，也能真实体验你一言我一语！）。
     */
    private String buildStubRoleReply(
            AgentPersonaProfile role,
            int turnIndex,
            String userText,
            List<SpeakerTurnEvent> previousTurns
    ) {
        String prevName = previousTurns.isEmpty() ? "" : previousTurns.get(previousTurns.size() - 1).speakerName();
        return switch (role.id()) {
            case "joy" -> turnIndex == 0
                    ? "哇！先别光盯着压力看呀，你都走到这一步已经超棒了，咱们先把最容易搞定的一小块拿下怎么样？"
                    : prevName + "你别老把气氛搞得那么紧张嘛！你看人家明明一直在往前推进，咱们先挑个小突破口开干就顺了！";
            case "sadness" -> turnIndex == 0
                    ? "听起来真的好累呀……不想立刻打起精神也没关系，我先静静陪你缓一会儿。"
                    : prevName + "你先慢一点啦，人家这会儿肯定已经撑很久了，先允许自己歇两分钟再想办法吧。";
            case "anger" -> turnIndex == 0
                    ? "这也太让人窝火了吧！明明你已经够努力了，凭什么还得受这股闷气，想吐槽就痛快说出来！"
                    : prevName + "说得太客气了！这事本来就不该全怪你，先把不爽发泄出来才有力气继续干！";
            case "fear" -> turnIndex == 0
                    ? "等等等等！先别急，咱们先把最容易出岔子的那个关键点单独检查一遍，确认没漏洞心里才踏实！"
                    : "话是这么说啦" + prevName + "，不过咱们顺手列个三分钟检查清单留个备份总没错吧？";
            case "disgust" -> turnIndex == 0
                    ? "咦，这种又费神又没回报的烂摊子也值得你纠结这么久呀？先挑体面又省力的办法解决掉算啦！"
                    : "行吧行吧" + prevName + "，看在人家这么认真的份上我就附议一半，但下次可别再委屈自己接这种糟心活咯！";
            default -> turnIndex == 0
                    ? "我听到你说的「" + abbreviate(userText) + "」啦，咱们一起聊聊看？"
                    : "听完" + prevName + "的话，我也觉得可以从另一个角度看看，你现在最在意哪一点呀？";
        };
    }

    private String abbreviate(String text) {
        return text.length() <= 16 ? text : text.substring(0, 16) + "…";
    }

    private boolean isPreemptedOrDisconnected(LeaseToken lease, AtomicBoolean clientDisconnected) {
        return clientDisconnected.get() || !epochRegistry.isCurrent(lease.sessionId(), lease.leaseVersion());
    }

    private void sendEventQuietly(
            SseEmitter emitter,
            String eventName,
            Object payload,
            AtomicBoolean clientDisconnected
    ) {
        if (clientDisconnected.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(eventName).data(payload));
        } catch (IOException | IllegalStateException ex) {
            clientDisconnected.set(true);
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
}

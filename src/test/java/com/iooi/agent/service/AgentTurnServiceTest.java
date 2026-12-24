package com.iooi.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.agent.dto.AgentTurnRequest;
import com.iooi.agent.dto.AgentTurnResponse;
import com.iooi.agent.entity.AgentRunEntity;
import com.iooi.agent.llm.DynamicPromptAssembler;
import com.iooi.agent.llm.LlmGateway;
import com.iooi.agent.llm.LlmInvocationException;
import com.iooi.agent.llm.LlmProperties;
import com.iooi.agent.llm.LlmStructuredReply;
import com.iooi.agent.llm.LlmTurnRequest;
import com.iooi.agent.repository.AgentMessageRepository;
import com.iooi.agent.repository.AgentRunRepository;
import com.iooi.agent.repository.AgentToolCallRepository;
import com.iooi.agent.service.AgentSessionLeaseManager.LeaseToken;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.emotion.service.EmotionService;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link AgentTurnService} 核心链路单元测试：
 * 覆盖正常对话、断网重传幂等缓存、高风险安全护栏短路、每用户每日限额、模型超时降级与只读工具挂载。
 */
@ExtendWith(MockitoExtension.class)
class AgentTurnServiceTest {

    @Mock private EmotionService emotionService;
    @Mock private AgentSessionLeaseManager leaseManager;
    @Mock private LlmGateway llmGateway;
    @Mock private UserRepository userRepository;
    @Mock private AgentRunRepository runRepository;
    @Mock private AgentMessageRepository messageRepository;
    @Mock private AgentToolCallRepository toolCallRepository;
    @Mock private AgentMemoryService memoryService;
    @Mock private MemoryExtractionService memoryExtractionService;
    @Mock private EmotionInteractionRepository emotionRepository;

    private AgentTurnService service;

    @BeforeEach
    void setUp() {
        service = new AgentTurnService(
                emotionService,
                leaseManager,
                new SafetyGuard(),
                new DynamicPromptAssembler(),
                llmGateway,
                new LlmProperties("stub", 15, 100),
                userRepository,
                runRepository,
                messageRepository,
                toolCallRepository,
                memoryService,
                memoryExtractionService,
                emotionRepository
        );
    }

    @Test
    void executesNormalTurnWithExternalPromptAndCommitsWithFencing() {
        AgentTurnRequest req = buildRequest("evt-1", "今天写代码跑通了，好开心！", "happy");
        when(emotionService.uploadInternal(eq(42L), eq(7L), any(), eq("sess-001")))
                .thenReturn(new EmotionUploadResponse(101L, false));
        when(leaseManager.acquireLease(42L, 7L, "sess-001", 20L)).thenReturn(new LeaseToken(3L, 1L));
        when(runRepository.countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(eq(42L), any(), any()))
                .thenReturn(0L);
        when(userRepository.findById(42L))
                .thenReturn(Optional.of(new UserEntity("alice", "", "hash", OffsetDateTime.now())));
        when(messageRepository.findTop6BySessionIdOrderByCreatedAtDescIdDesc(3L)).thenReturn(List.of());
        when(memoryService.recallForDialogue(eq(42L), any(), eq(5))).thenReturn(List.of());
        when(llmGateway.generateCompanionReply(any(LlmTurnRequest.class)))
                .thenReturn(new LlmStructuredReply("太棒啦，为你开心！", "cheerful_egg", "warm", "anim_happy_jump"));
        stubCommitReturnWithId(12L);

        AgentTurnResponse resp = service.executeTurn(42L, 7L, req);

        assertThat(resp.runId()).isEqualTo(12L);
        assertThat(resp.sessionId()).isEqualTo(3L);
        assertThat(resp.interactionId()).isEqualTo(101L);
        assertThat(resp.status()).isEqualTo("completed");
        assertThat(resp.reason()).isEmpty();
        assertThat(resp.assetId()).isEqualTo("anim_happy_jump");
        assertThat(resp.reply()).isEqualTo("太棒啦，为你开心！");

        // 确认外置 Prompt 模板已加载、日常闲聊未多余挂载工具，且完成后异步触发长期记忆提炼
        ArgumentCaptor<LlmTurnRequest> llmCaptor = ArgumentCaptor.forClass(LlmTurnRequest.class);
        verify(llmGateway).generateCompanionReply(llmCaptor.capture());
        assertThat(llmCaptor.getValue().systemPrompt()).contains("IOOI 情绪蛋").contains("anim_happy_jump");
        assertThat(llmCaptor.getValue().toolCallbacks()).isEmpty();
        verify(memoryExtractionService).extractAsync(eq(42L), eq(101L), eq("今天写代码跑通了，好开心！"), eq("happy"), eq("太棒啦，为你开心！"));
    }

    @Test
    void returnsCachedRunIdempotentlyOnDuplicateEventWithoutCallingLlm() {
        AgentTurnRequest req = buildRequest("evt-dup", "重复上传", "happy");
        when(emotionService.uploadInternal(eq(42L), eq(7L), any(), eq("sess-001")))
                .thenReturn(new EmotionUploadResponse(101L, true));

        AgentRunEntity existing = AgentRunEntity.completed(
                3L, 101L, 42L, 7L, 1, "历史缓存回复", "cheerful_egg", "warm", "anim_happy_jump", OffsetDateTime.now()
        );
        ReflectionTestUtils.setField(existing, "id", 12L);
        when(runRepository.findByInteractionId(101L)).thenReturn(Optional.of(existing));
        when(toolCallRepository.findByRunIdOrderByIdAsc(12L)).thenReturn(List.of());

        AgentTurnResponse resp = service.executeTurn(42L, 7L, req);

        assertThat(resp.runId()).isEqualTo(12L);
        assertThat(resp.reply()).isEqualTo("历史缓存回复");
        verify(leaseManager, never()).acquireLease(anyLong(), anyLong(), any(), anyLong());
        verify(llmGateway, never()).generateCompanionReply(any());
    }

    @Test
    void shortCircuitsLlmOnSafetyGuardAndQuotaExceeded() {
        // 1. 高风险文本触发安全护栏短路，不调用 LLM
        AgentTurnRequest dangerReq = buildRequest("evt-safe", "好难过，真的不想活了", "sad");
        when(emotionService.uploadInternal(eq(42L), eq(7L), any(), eq("sess-001")))
                .thenReturn(new EmotionUploadResponse(102L, false));
        when(leaseManager.acquireLease(42L, 7L, "sess-001", 20L)).thenReturn(new LeaseToken(3L, 1L));
        stubCommitReturnWithId(13L);

        AgentTurnResponse safeResp = service.executeTurn(42L, 7L, dangerReq);
        assertThat(safeResp.status()).isEqualTo("degraded");
        assertThat(safeResp.reason()).isEqualTo(SafetyGuard.REASON_SAFETY_GUARD);
        assertThat(safeResp.assetId()).isEqualTo("anim_hug_warm");
        verify(llmGateway, never()).generateCompanionReply(any());

        // 2. 达到每用户每日限额时优雅降级，不继续消耗余额
        AgentTurnRequest normalReq = buildRequest("evt-quota", "今天天气不错", "neutral");
        when(emotionService.uploadInternal(eq(42L), eq(7L), any(), eq("sess-001")))
                .thenReturn(new EmotionUploadResponse(103L, false));
        when(runRepository.countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(eq(42L), any(), any()))
                .thenReturn(100L);
        stubCommitReturnWithId(14L);

        AgentTurnResponse quotaResp = service.executeTurn(42L, 7L, normalReq);
        assertThat(quotaResp.status()).isEqualTo("degraded");
        assertThat(quotaResp.reason()).isEqualTo(AgentTurnService.REASON_QUOTA_EXCEEDED);
        verify(llmGateway, never()).generateCompanionReply(any());
    }

    @Test
    void gracefullyDegradesOnLlmTimeoutAndMountsToolsForHistoryQuestions() {
        AgentTurnRequest req = buildRequest("evt-tool", "我最近几天情绪怎么样？", "sad");
        when(emotionService.uploadInternal(eq(42L), eq(7L), any(), eq("sess-001")))
                .thenReturn(new EmotionUploadResponse(104L, false));
        when(leaseManager.acquireLease(42L, 7L, "sess-001", 20L)).thenReturn(new LeaseToken(3L, 2L));
        when(runRepository.countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(eq(42L), any(), any()))
                .thenReturn(1L);
        when(userRepository.findById(42L))
                .thenReturn(Optional.of(new UserEntity("alice", "", "hash", OffsetDateTime.now())));
        when(messageRepository.findTop6BySessionIdOrderByCreatedAtDescIdDesc(3L)).thenReturn(List.of());
        when(memoryService.recallForDialogue(eq(42L), any(), eq(5))).thenReturn(List.of());
        when(emotionRepository.findByUserIdOrderByOccurredAtDescIdDesc(eq(42L), any())).thenReturn(Page.empty());

        // 模拟模型在调用工具后发生超时，验证审计记录与降级回复均完好返回
        when(llmGateway.providerName()).thenReturn("deepseek:deepseek-chat");
        when(llmGateway.generateCompanionReply(any(LlmTurnRequest.class))).thenAnswer(inv -> {
            LlmTurnRequest turnReq = inv.getArgument(0);
            assertThat(turnReq.toolCallbacks()).hasSize(1);
            AgentReadOnlyTools tools = (AgentReadOnlyTools) turnReq.toolCallbacks().get(0);
            tools.queryRecentEmotions();
            throw new LlmInvocationException(LlmInvocationException.REASON_TIMEOUT, "read timed out", null);
        });
        stubCommitReturnWithId(15L);

        AgentTurnResponse resp = service.executeTurn(42L, 7L, req);

        assertThat(resp.status()).isEqualTo("degraded");
        assertThat(resp.reason()).isEqualTo("timeout");
        assertThat(resp.assetId()).isEqualTo("anim_hug_warm");
        assertThat(resp.tools()).hasSize(1);
        assertThat(resp.tools().get(0).name()).isEqualTo(AgentReadOnlyTools.TOOL_RECENT_EMOTIONS);
        assertThat(resp.tools().get(0).status()).isEqualTo("ok");
    }

    private void stubCommitReturnWithId(Long runId) {
        doAnswer(inv -> {
            AgentRunEntity run = inv.getArgument(1);
            ReflectionTestUtils.setField(run, "id", runId);
            return run;
        }).when(leaseManager).commitRunWithFencing(any(), any(), any(), anyList());
    }

    private AgentTurnRequest buildRequest(String eventId, String text, String emotion) {
        return new AgentTurnRequest(
                "sess-001", eventId, OffsetDateTime.parse("2026-12-24T09:30:00+08:00"),
                text, emotion, "", "", "", "wifi"
        );
    }
}

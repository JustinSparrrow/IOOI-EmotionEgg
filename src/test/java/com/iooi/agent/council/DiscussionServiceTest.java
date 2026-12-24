package com.iooi.agent.council;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.agent.dto.DiscussionStreamEvents.DiscussionDoneEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.DiscussionInterruptedEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.MemoriesRecalledEvent;
import com.iooi.agent.dto.DiscussionStreamEvents.SpeakerTurnEvent;
import com.iooi.agent.dto.DiscussionStreamRequest;
import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.entity.AgentRunEntity;
import com.iooi.agent.llm.LlmGateway;
import com.iooi.agent.llm.LlmStructuredReply;
import com.iooi.agent.llm.LlmProperties;
import com.iooi.agent.llm.LlmTurnRequest;
import com.iooi.agent.repository.AgentMessageRepository;
import com.iooi.agent.repository.AgentRunRepository;
import com.iooi.agent.service.AgentMemoryService;
import com.iooi.agent.service.AgentSessionLeaseManager;
import com.iooi.agent.service.AgentSessionLeaseManager.LeaseToken;
import com.iooi.agent.service.MemoryExtractionService;
import com.iooi.agent.service.SafetyGuard;
import com.iooi.agent.speech.StubSpeechGateway;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.emotion.service.EmotionService;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link DiscussionService} 单元测试：
 * 验证多小人逐条接力发言、防“左脚踩右脚”复读自动纠偏、以及 Barge-In 随时打断的 Epoch 抢占中止。
 */
@ExtendWith(MockitoExtension.class)
class DiscussionServiceTest {

    @Mock private EmotionService emotionService;
    @Mock private AgentSessionLeaseManager leaseManager;
    @Mock private LlmGateway llmGateway;
    @Mock private UserRepository userRepository;
    @Mock private AgentRunRepository runRepository;
    @Mock private AgentMessageRepository messageRepository;
    @Mock private AgentMemoryService memoryService;
    @Mock private MemoryExtractionService memoryExtractionService;
    @Mock private EmotionInteractionRepository emotionRepository;

    private DiscussionEpochRegistry epochRegistry;
    private DiscussionService discussionService;

    @BeforeEach
    void setUp() {
        AgentRosterLoader rosterLoader = new AgentRosterLoader();
        epochRegistry = new DiscussionEpochRegistry();
        discussionService = new DiscussionService(
                emotionService,
                leaseManager,
                epochRegistry,
                rosterLoader,
                new SpeakerRouter(rosterLoader),
                new DiscussionGuardrails(),
                new SafetyGuard(),
                llmGateway,
                new StubSpeechGateway(),
                new LlmProperties("deepseek", 15, 100),
                userRepository,
                runRepository,
                messageRepository,
                memoryService,
                memoryExtractionService,
                emotionRepository
        );
    }

    @Test
    void relaysTwoSpeakersAndRetriesWhenSecondSpeakerCopiesFirst() {
        when(llmGateway.providerName()).thenReturn("deepseek:deepseek-chat");
        when(runRepository.countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(eq(42L), any(), any()))
                .thenReturn(0L);
        when(userRepository.findById(42L))
                .thenReturn(Optional.of(new UserEntity("alice", "", "hash", OffsetDateTime.now())));
        when(messageRepository.findTop6BySessionIdOrderByCreatedAtDescIdDesc(3L)).thenReturn(List.of());
        when(memoryService.recallForDialogue(eq(42L), any(), eq(5))).thenReturn(List.of(
                new MemorySearchItemResponse(9L, "episodic", "下周二上午九点要毕业答辩", 0.81, MemorySearchItemResponse.STRATEGY_VECTOR)
        ));

        // 模拟：第 1 位怕怕发言 -> 第 2 位乐乐首次偷懒复读怕怕 -> 触发硬锁重生成后给出真正不同视角！
        when(llmGateway.generateCompanionReply(any(LlmTurnRequest.class)))
                .thenReturn(new LlmStructuredReply(
                        "先别慌，咱们先把明天答辩算错的那页数据核对一遍最稳妥！", "fear", "cautious", "anim_curious_tilt"))
                .thenReturn(new LlmStructuredReply(
                        "别慌，咱们先把明天答辩算错的那页数据核对一遍最稳妥啦！", "joy", "energetic", "anim_happy_jump"))
                .thenReturn(new LlmStructuredReply(
                        "怕怕别光盯着错漏呀，你看 TA 其余十几页都做得超扎实，改完这一页明天直接拿第一！", "joy", "energetic", "anim_happy_jump"));

        stubCommitWithRunId(55L);
        epochRegistry.advance(3L, 1L);

        List<String> eventNames = new ArrayList<>();
        List<SpeakerTurnEvent> turns = new ArrayList<>();
        DiscussionDoneEvent[] doneHolder = new DiscussionDoneEvent[1];

        DiscussionStreamRequest req = new DiscussionStreamRequest(
                "sess-1", "evt-1", OffsetDateTime.parse("2026-12-24T10:00:00+08:00"),
                "明天答辩有页数据算错了好紧张", "fear", null, 2, null, "wifi"
        );

        discussionService.executeDiscussionPipeline(
                42L, 7L, new LeaseToken(3L, 1L), 101L,
                req.text(), "fear", req, new AtomicBoolean(false),
                (name, payload) -> {
                    eventNames.add(name);
                    if (payload instanceof SpeakerTurnEvent turn) {
                        turns.add(turn);
                    } else if (payload instanceof DiscussionDoneEvent done) {
                        doneHolder[0] = done;
                    }
                }
        );

        assertThat(eventNames).containsExactly(
                "session_started", "memories_recalled", "speaker_turn", "speaker_turn", "discussion_done"
        );
        assertThat(turns).extracting(SpeakerTurnEvent::speakerId).containsExactly("fear", "joy");
        assertThat(turns.get(1).text()).contains("怕怕别光盯着错漏");
        assertThat(doneHolder[0].runId()).isEqualTo(55L);
        assertThat(doneHolder[0].status()).isEqualTo("completed");
        // 验证第 2 位因复读被硬锁拦下后确实触发了 1 次重生成（共调 LLM 3 次），且完成后异步触发记忆提炼
        verify(llmGateway, times(3)).generateCompanionReply(any(LlmTurnRequest.class));
        verify(memoryExtractionService).extractAsync(eq(42L), eq(101L), any(), eq("fear"), any());
    }

    @Test
    void stopsRemainingSpeakersImmediatelyWhenPreemptedByHigherEpochBargeIn() {
        when(llmGateway.providerName()).thenReturn("stub");
        when(runRepository.countByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(eq(42L), any(), any()))
                .thenReturn(0L);
        when(userRepository.findById(42L))
                .thenReturn(Optional.of(new UserEntity("alice", "", "hash", OffsetDateTime.now())));
        when(messageRepository.findTop6BySessionIdOrderByCreatedAtDescIdDesc(3L)).thenReturn(List.of());
        when(memoryService.recallForDialogue(eq(42L), any(), eq(5))).thenReturn(List.of(
                new MemorySearchItemResponse(9L, "episodic", "下周二上午九点要毕业答辩", 0.81, MemorySearchItemResponse.STRATEGY_VECTOR)
        ));
        stubCommitWithRunId(56L);

        epochRegistry.advance(3L, 1L);
        List<SpeakerTurnEvent> turns = new ArrayList<>();
        DiscussionInterruptedEvent[] interruptedHolder = new DiscussionInterruptedEvent[1];

        DiscussionStreamRequest req = new DiscussionStreamRequest(
                "sess-1", "evt-barge", OffsetDateTime.parse("2026-12-24T10:01:00+08:00"),
                "明天答辩好紧张", "fear", null, 3, null, "wifi"
        );

        // 模拟：第 1 位怕怕刚说完并推给用户，用户立刻插话把会话 Epoch 抢占推到 #2！
        discussionService.executeDiscussionPipeline(
                42L, 7L, new LeaseToken(3L, 1L), 102L,
                req.text(), "fear", req, new AtomicBoolean(false),
                (name, payload) -> {
                    if (payload instanceof SpeakerTurnEvent turn) {
                        turns.add(turn);
                        epochRegistry.advance(3L, 2L);
                    } else if (payload instanceof DiscussionInterruptedEvent interrupted) {
                        interruptedHolder[0] = interrupted;
                    }
                }
        );

        // 原本计划 3 位小人，只说完第 1 位就被抢占中止，剩下 2 位零浪费！
        assertThat(turns).hasSize(1);
        assertThat(interruptedHolder[0]).isNotNull();
        assertThat(interruptedHolder[0].epoch()).isEqualTo(1L);
        assertThat(interruptedHolder[0].supersededBy()).isEqualTo(2L);
        assertThat(interruptedHolder[0].spokenCount()).isEqualTo(1);
    }

    private void stubCommitWithRunId(Long runId) {
        doAnswer(inv -> {
            AgentRunEntity run = inv.getArgument(1);
            ReflectionTestUtils.setField(run, "id", runId);
            return run;
        }).when(leaseManager).commitDiscussionWithFencing(any(), any(), any(), anyList(), anyList(), anyBoolean());
    }
}

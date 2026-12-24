package com.iooi.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.agent.embedding.EmbeddingProperties;
import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.llm.LlmGateway;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link MemoryExtractionService} 单元测试：
 * 覆盖 LLM JSON 结构化提炼、Stub 规则兜底提炼、敏感隐私拒存护栏与 {@code memory_paused} 隐私总开关。
 */
@ExtendWith(MockitoExtension.class)
class MemoryExtractionServiceTest {

    @Mock private LlmGateway llmGateway;
    @Mock private AgentMemoryService memoryService;
    @Mock private UserRepository userRepository;

    private MemoryExtractionService extractionService;

    @BeforeEach
    void setUp() {
        extractionService = new MemoryExtractionService(
                llmGateway,
                memoryService,
                userRepository,
                EmbeddingProperties.defaults("stub"),
                new ObjectMapper()
        );
    }

    @Test
    void extractsStructuredMemoriesFromLlmJsonAndCapsAtTwo() {
        UserEntity user = new UserEntity("alice", "", "hash", OffsetDateTime.now());
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));
        when(llmGateway.providerName()).thenReturn("deepseek:deepseek-flash");
        when(llmGateway.completeJsonPrompt(anyString(), anyString(), anyDouble())).thenReturn(Optional.of("""
                {
                  "memories": [
                    {"memory_type": "preference", "content": "用户喜欢喝冰美式和打羽毛球"},
                    {"memory_type": "episodic", "content": "用户下周二上午有毕业答辩"},
                    {"memory_type": "episodic", "content": "第三条应被上限截断"}
                  ]
                }
                """));
        when(memoryService.upsertExtractedMemory(eq(42L), eq(101L), anyString(), anyString()))
                .thenReturn(AgentMemoryService.UpsertOutcome.CREATED);

        int count = extractionService.extractAndSave(
                42L, 101L, "我平时喜欢喝冰美式和打羽毛球，下周二还要答辩好紧张", "fear", "[怕怕] 先检查一下PPT"
        );

        assertThat(count).isEqualTo(2);
        verify(memoryService).upsertExtractedMemory(42L, 101L, AgentMemoryEntity.TYPE_PREFERENCE, "用户喜欢喝冰美式和打羽毛球");
        verify(memoryService).upsertExtractedMemory(42L, 101L, AgentMemoryEntity.TYPE_EPISODIC, "用户下周二上午有毕业答辩");
        verify(memoryService, never()).upsertExtractedMemory(42L, 101L, AgentMemoryEntity.TYPE_EPISODIC, "第三条应被上限截断");
    }

    @Test
    void fallsBackToRuleExtractionInStubModeAndSkipsTrivialGreetings() {
        UserEntity user = new UserEntity("alice", "", "hash", OffsetDateTime.now());
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));
        when(llmGateway.providerName()).thenReturn("stub");
        when(memoryService.upsertExtractedMemory(eq(42L), eq(102L), eq(AgentMemoryEntity.TYPE_PREFERENCE), anyString()))
                .thenReturn(AgentMemoryService.UpsertOutcome.CREATED);

        int saved = extractionService.extractAndSave(42L, 102L, "我最喜欢在下雨天听轻音乐喝热可可", "happy", "好呀");
        assertThat(saved).isEqualTo(1);

        int trivial = extractionService.extractAndSave(42L, 103L, "你好呀今天天气不错", "neutral", "你好");
        assertThat(trivial).isZero();
    }

    @Test
    void blocksSensitivePersonalDataAndRespectsMemoryPausedToggle() {
        // 1. 开启隐私暂停时绝不写入
        UserEntity pausedUser = new UserEntity("bob", "", "hash", OffsetDateTime.now());
        pausedUser.setMemoryPaused(true, OffsetDateTime.now());
        when(userRepository.findById(43L)).thenReturn(Optional.of(pausedUser));

        assertThat(extractionService.extractAndSave(43L, 201L, "我喜欢打篮球", "happy", "不错")).isZero();
        verify(memoryService, never()).upsertExtractedMemory(anyLong(), any(), anyString(), anyString());

        // 2. 包含手机号/密码等敏感隐私数据时前置拦截拒存
        UserEntity normalUser = new UserEntity("alice", "", "hash", OffsetDateTime.now());
        when(userRepository.findById(42L)).thenReturn(Optional.of(normalUser));

        assertThat(extractionService.extractAndSave(42L, 202L, "我的手机号是13800138000帮我记一下", "neutral", "好的")).isZero();
        assertThat(extractionService.extractAndSave(42L, 203L, "我的银行卡密码是123456", "neutral", "好的")).isZero();
        verify(memoryService, never()).upsertExtractedMemory(anyLong(), any(), anyString(), anyString());
    }
}

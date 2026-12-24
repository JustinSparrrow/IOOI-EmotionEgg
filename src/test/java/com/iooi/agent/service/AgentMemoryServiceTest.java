package com.iooi.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.agent.dto.CreateMemoryRequest;
import com.iooi.agent.dto.MemoryItemResponse;
import com.iooi.agent.dto.MemoryPreferenceResponse;
import com.iooi.agent.dto.MemoryReindexResponse;
import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.embedding.EmbeddingProperties;
import com.iooi.agent.embedding.StubEmbeddingGateway;
import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.repository.AgentMemoryRepository;
import com.iooi.agent.repository.AgentMemoryRepository.MemorySimilarityRow;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.entity.EmotionInteractionEntity;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link AgentMemoryService} 单元测试：
 * 验证偏好/情景记忆写入与自动向量化、语义去重合并、pgvector 语义召回与兜底、增量回填、跨用户越权拦截与隐私总开关。
 */
@ExtendWith(MockitoExtension.class)
class AgentMemoryServiceTest {

    @Mock private AgentMemoryRepository memoryRepository;
    @Mock private EmotionInteractionRepository emotionRepository;
    @Mock private UserRepository userRepository;

    private AgentMemoryService service;

    @BeforeEach
    void setUp() {
        service = new AgentMemoryService(
                memoryRepository,
                emotionRepository,
                userRepository,
                new StubEmbeddingGateway(512),
                EmbeddingProperties.defaults("stub")
        );
    }

    @Test
    void createMemorySupportsPreferenceAndEpisodicAndPersistsVectorEmbedding() {
        EmotionInteractionEntity owned = new EmotionInteractionEntity(
                42L, 7L, "evt-1", OffsetDateTime.now(), OffsetDateTime.now(),
                "打羽毛球", "happy", "", "", "", "wifi", ""
        );
        when(emotionRepository.findByIdAndUserId(101L, 42L)).thenReturn(Optional.of(owned));
        when(emotionRepository.findByIdAndUserId(999L, 42L)).thenReturn(Optional.empty());
        when(memoryRepository.saveAndFlush(any(AgentMemoryEntity.class))).thenAnswer(inv -> {
            AgentMemoryEntity e = inv.getArgument(0);
            ReflectionTestUtils.setField(e, "id", 5L);
            return e;
        });

        // 1. 默认创建永不过期的 preference 记忆并自动写入 512 维向量
        MemoryItemResponse pref = service.createMemory(42L, new CreateMemoryRequest(101L, " 喜欢打羽毛球 ", null));
        assertThat(pref.id()).isEqualTo(5L);
        assertThat(pref.memoryType()).isEqualTo(AgentMemoryEntity.TYPE_PREFERENCE);
        assertThat(pref.content()).isEqualTo("喜欢打羽毛球");
        assertThat(pref.expiresAt()).isNull();
        verify(memoryRepository).updateEmbedding(eq(5L), anyString());

        // 2. 显式创建 30 天过期的 episodic 记忆
        MemoryItemResponse episodic = service.createMemory(42L, new CreateMemoryRequest(null, "下周数学期末考", "episodic"));
        assertThat(episodic.memoryType()).isEqualTo(AgentMemoryEntity.TYPE_EPISODIC);
        assertThat(episodic.expiresAt()).isNotNull();

        // 3. 关联非本人 interaction_id 返回 404 防越权
        assertThatThrownBy(() -> service.createMemory(42L, new CreateMemoryRequest(999L, "越权测试", null)))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);

        // 4. 非法 memory_type 返回 400
        assertThatThrownBy(() -> service.createMemory(42L, new CreateMemoryRequest(null, "测试", "unknown")))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void upsertExtractedMemoryMergesDuplicateWhenSimilarityExceedsDedupThreshold() {
        MemorySimilarityRow nearHit = mock(MemorySimilarityRow.class);
        when(nearHit.getId()).thenReturn(9L);
        when(nearHit.getSimilarity()).thenReturn(0.92);
        when(memoryRepository.searchSimilarActiveMemories(eq(42L), any(), anyString(), eq(1)))
                .thenReturn(List.of(nearHit));

        AgentMemoryEntity existing = AgentMemoryEntity.episodic(42L, 10L, "下周二毕业答辩", OffsetDateTime.now());
        ReflectionTestUtils.setField(existing, "id", 9L);
        when(memoryRepository.findByIdAndUserId(9L, 42L)).thenReturn(Optional.of(existing));
        when(memoryRepository.saveAndFlush(existing)).thenReturn(existing);

        AgentMemoryService.UpsertOutcome outcome = service.upsertExtractedMemory(
                42L, 12L, AgentMemoryEntity.TYPE_EPISODIC, "下周二上午九点要毕业答辩"
        );

        assertThat(outcome).isEqualTo(AgentMemoryService.UpsertOutcome.MERGED);
        assertThat(existing.getContent()).isEqualTo("下周二上午九点要毕业答辩");
        verify(memoryRepository).updateEmbedding(eq(9L), anyString());
    }

    @Test
    void recallForDialogueBlendsVectorHitsAndRecentFallback() {
        MemorySimilarityRow vecHit = mock(MemorySimilarityRow.class);
        when(vecHit.getId()).thenReturn(11L);
        when(vecHit.getMemoryType()).thenReturn(AgentMemoryEntity.TYPE_EPISODIC);
        when(vecHit.getContent()).thenReturn("下周二上午毕业答辩很紧张");
        when(vecHit.getSimilarity()).thenReturn(0.78);

        when(memoryRepository.searchSimilarActiveMemories(eq(42L), any(), anyString(), anyInt()))
                .thenReturn(List.of(vecHit));

        AgentMemoryEntity prefEntity = AgentMemoryEntity.preference(42L, null, "喜欢喝冰美式", OffsetDateTime.now());
        ReflectionTestUtils.setField(prefEntity, "id", 12L);
        when(memoryRepository.findActiveByUserId(eq(42L), any(), any())).thenReturn(List.of(prefEntity));

        List<MemorySearchItemResponse> recalled = service.recallForDialogue(42L, "答辩压力大", 2);

        assertThat(recalled).hasSize(2);
        assertThat(recalled.get(0).id()).isEqualTo(11L);
        assertThat(recalled.get(0).strategy()).isEqualTo(MemorySearchItemResponse.STRATEGY_VECTOR);
        assertThat(recalled.get(0).similarity()).isEqualTo(0.78);
        assertThat(recalled.get(1).id()).isEqualTo(12L);
        assertThat(recalled.get(1).strategy()).isEqualTo(MemorySearchItemResponse.STRATEGY_RECENT_FALLBACK);
    }

    @Test
    void reindexAndPreferenceReportVectorCoverageAndCleanupDeletesExpired() {
        AgentMemoryEntity missing = AgentMemoryEntity.preference(42L, null, "喜欢猫猫", OffsetDateTime.now());
        ReflectionTestUtils.setField(missing, "id", 21L);
        when(memoryRepository.findActiveWithoutEmbedding(eq(42L), any(), anyInt())).thenReturn(List.of(missing));

        MemoryReindexResponse reindexed = service.reindexMissingEmbeddings(42L);
        assertThat(reindexed.scanned()).isEqualTo(1);
        assertThat(reindexed.updated()).isEqualTo(1);
        verify(memoryRepository).updateEmbedding(eq(21L), anyString());

        UserEntity user = new UserEntity("alice", "", "hash", OffsetDateTime.now());
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));
        when(memoryRepository.findActiveByUserId(eq(42L), any(), any())).thenReturn(List.of(missing));
        when(memoryRepository.countEmbeddedActiveByUserId(eq(42L), any())).thenReturn(1L);

        MemoryPreferenceResponse pref = service.getMemoryPreference(42L);
        assertThat(pref.paused()).isFalse();
        assertThat(pref.activeCount()).isEqualTo(1L);
        assertThat(pref.embeddedCount()).isEqualTo(1L);
        assertThat(pref.embeddingDimension()).isEqualTo(512);

        when(memoryRepository.deleteExpiredMemories(any())).thenReturn(3);
        assertThat(service.cleanupExpiredMemories()).isEqualTo(3);
    }

    @Test
    void deleteMemoryAndTogglePreferenceEnforceOwnership() {
        AgentMemoryEntity owned = AgentMemoryEntity.preference(42L, null, "喜欢猫猫", OffsetDateTime.now());
        when(memoryRepository.findByIdAndUserId(5L, 42L)).thenReturn(Optional.of(owned));
        when(memoryRepository.findByIdAndUserId(8L, 42L)).thenReturn(Optional.empty());

        service.deleteMemory(42L, 5L);
        verify(memoryRepository).delete(owned);

        assertThatThrownBy(() -> service.deleteMemory(42L, 8L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);

        UserEntity user = new UserEntity("alice", "", "hash", OffsetDateTime.now());
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));

        service.updateMemoryPreference(42L, true);
        assertThat(user.isMemoryPaused()).isTrue();
        verify(userRepository).save(user);
        verify(memoryRepository, never()).deleteExpiredMemories(any());
    }
}

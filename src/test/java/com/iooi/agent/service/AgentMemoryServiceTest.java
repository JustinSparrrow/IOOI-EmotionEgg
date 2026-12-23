package com.iooi.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.agent.dto.CreateMemoryRequest;
import com.iooi.agent.dto.MemoryItemResponse;
import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.repository.AgentMemoryRepository;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.entity.EmotionInteractionEntity;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link AgentMemoryService} 单元测试：验证偏好/情景记忆写入、跨用户越权拦截、删除与隐私总开关。
 */
@ExtendWith(MockitoExtension.class)
class AgentMemoryServiceTest {

    @Mock private AgentMemoryRepository memoryRepository;
    @Mock private EmotionInteractionRepository emotionRepository;
    @Mock private UserRepository userRepository;

    private AgentMemoryService service;

    @BeforeEach
    void setUp() {
        service = new AgentMemoryService(memoryRepository, emotionRepository, userRepository);
    }

    @Test
    void createMemorySupportsPreferenceAndEpisodicAndChecksInteractionOwnership() {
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

        // 1. 默认创建永不过期的 preference 记忆
        MemoryItemResponse pref = service.createMemory(42L, new CreateMemoryRequest(101L, " 喜欢打羽毛球 ", null));
        assertThat(pref.id()).isEqualTo(5L);
        assertThat(pref.memoryType()).isEqualTo(AgentMemoryEntity.TYPE_PREFERENCE);
        assertThat(pref.content()).isEqualTo("喜欢打羽毛球");
        assertThat(pref.expiresAt()).isNull();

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
    }
}

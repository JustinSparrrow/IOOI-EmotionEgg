package com.iooi.agent.service;

import com.iooi.agent.dto.CreateMemoryRequest;
import com.iooi.agent.dto.MemoryItemResponse;
import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.repository.AgentMemoryRepository;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 长期记忆与隐私偏好管理业务服务（所有操作强绑定当前登录 {@code userId} 防越权）。
 */
@Service
public class AgentMemoryService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_LIST_SIZE = 100;

    private final AgentMemoryRepository memoryRepository;
    private final EmotionInteractionRepository emotionRepository;
    private final UserRepository userRepository;

    public AgentMemoryService(
            AgentMemoryRepository memoryRepository,
            EmotionInteractionRepository emotionRepository,
            UserRepository userRepository
    ) {
        this.memoryRepository = memoryRepository;
        this.emotionRepository = emotionRepository;
        this.userRepository = userRepository;
    }

    /**
     * 查看当前用户未过期的有效记忆列表（按 ID 倒序，最多返回 100 条）。
     */
    @Transactional(readOnly = true)
    public List<MemoryItemResponse> listActiveMemories(Long userId) {
        return memoryRepository.findActiveByUserId(userId, OffsetDateTime.now(SHANGHAI), PageRequest.of(0, MAX_LIST_SIZE))
                .stream()
                .map(MemoryItemResponse::from)
                .toList();
    }

    /**
     * 手动写入一条记忆（默认写入永不过期的 {@code preference} 偏好记忆，也可显式指定 30 天 {@code episodic}）。
     *
     * <p>若请求中指定了 {@code interaction_id}，会强校验该事件归属当前用户，防止越权关联他人记录。
     */
    @Transactional
    public MemoryItemResponse createMemory(Long userId, CreateMemoryRequest req) {
        String content = req.content().trim();
        if (content.isEmpty()) {
            throw ApiException.badRequest("记忆内容 content 不能为空");
        }

        if (req.interactionId() != null) {
            emotionRepository.findByIdAndUserId(req.interactionId(), userId)
                    .orElseThrow(() -> ApiException.notFound("关联的情绪交互记录不存在"));
        }

        String rawType = req.memoryType() == null || req.memoryType().isBlank()
                ? AgentMemoryEntity.TYPE_PREFERENCE
                : req.memoryType().trim().toLowerCase(Locale.ROOT);

        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        AgentMemoryEntity entity = switch (rawType) {
            case AgentMemoryEntity.TYPE_PREFERENCE ->
                    AgentMemoryEntity.preference(userId, req.interactionId(), content, now);
            case AgentMemoryEntity.TYPE_EPISODIC ->
                    AgentMemoryEntity.episodic(userId, req.interactionId(), content, now);
            default -> throw ApiException.badRequest("不支持的 memory_type，可选值: preference / episodic");
        };

        AgentMemoryEntity saved = memoryRepository.saveAndFlush(entity);
        return MemoryItemResponse.from(saved);
    }

    /**
     * 删除（遗忘）指定记忆（强校验归属关系，非本人或不存在统一返回 404）。
     */
    @Transactional
    public void deleteMemory(Long userId, Long memoryId) {
        AgentMemoryEntity memory = memoryRepository.findByIdAndUserId(memoryId, userId)
                .orElseThrow(() -> ApiException.notFound("记忆不存在"));
        memoryRepository.delete(memory);
    }

    /**
     * 开启或暂停自动记忆（更新 {@code users.memory_paused} 隐私总开关）。
     */
    @Transactional
    public void updateMemoryPreference(Long userId, boolean paused) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("用户不存在"));
        user.setMemoryPaused(paused, OffsetDateTime.now(SHANGHAI));
        userRepository.save(user);
    }
}

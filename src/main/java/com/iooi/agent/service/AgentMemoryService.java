package com.iooi.agent.service;

import com.iooi.agent.dto.CreateMemoryRequest;
import com.iooi.agent.dto.MemoryItemResponse;
import com.iooi.agent.dto.MemoryPreferenceResponse;
import com.iooi.agent.dto.MemoryReindexResponse;
import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.embedding.EmbeddingGateway;
import com.iooi.agent.embedding.EmbeddingProperties;
import com.iooi.agent.embedding.VectorLiteralCodec;
import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.repository.AgentMemoryRepository;
import com.iooi.agent.repository.AgentMemoryRepository.MemorySimilarityRow;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 长期记忆、pgvector 语义检索与隐私偏好管理核心服务（所有操作强绑定当前 {@code userId} 防越权）。
 *
 * <p>Stage 4 升级要点：
 * <ul>
 *   <li>写入记忆时自动通过 {@link EmbeddingGateway} 计算 512 维归一化向量并落库到 {@code pgvector}；</li>
 *   <li>支持语义相似度去重合并（超过 {@code dedupThreshold} 则刷新旧记忆而非重复插入）；</li>
 *   <li>对话召回升级为「pgvector 余弦 Top-K 语义检索 + 近期/偏好温和兜底」混合策略；</li>
 *   <li>定时清理已过期的 30 天情景记忆，保持 HNSW 向量索引紧凑高效。</li>
 * </ul>
 */
@Service
public class AgentMemoryService {

    public enum UpsertOutcome {
        CREATED,
        MERGED,
        SKIPPED
    }

    private static final Logger log = LoggerFactory.getLogger(AgentMemoryService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_LIST_SIZE = 100;
    private static final int MAX_SEARCH_TOP_K = 20;

    private final AgentMemoryRepository memoryRepository;
    private final EmotionInteractionRepository emotionRepository;
    private final UserRepository userRepository;
    private final EmbeddingGateway embeddingGateway;
    private final EmbeddingProperties embeddingProperties;

    public AgentMemoryService(
            AgentMemoryRepository memoryRepository,
            EmotionInteractionRepository emotionRepository,
            UserRepository userRepository,
            EmbeddingGateway embeddingGateway,
            EmbeddingProperties embeddingProperties
    ) {
        this.memoryRepository = memoryRepository;
        this.emotionRepository = emotionRepository;
        this.userRepository = userRepository;
        this.embeddingGateway = embeddingGateway;
        this.embeddingProperties = embeddingProperties;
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
     * 手动写入一条记忆（默认写入永不过期的 {@code preference} 偏好记忆，也可显式指定 30 天 {@code episodic}），
     * 并自动计算与写入 512 维语义向量。
     *
     * <p>注意：先在事务外或弱依赖方式请求向量网关，即使本地向量微服务暂未启动，记忆文本依然正常落库不失败。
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

        String normalizedType = normalizeMemoryType(req.memoryType());
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        AgentMemoryEntity entity = buildEntity(userId, req.interactionId(), normalizedType, content, now);

        AgentMemoryEntity saved = memoryRepository.saveAndFlush(entity);
        persistEmbeddingQuietly(saved.getId(), content);
        return MemoryItemResponse.from(saved);
    }

    /**
     * 后台自动提炼入库：带「语义余弦相似度去重 + 精确文本去重」护栏的幂等写入/合并。
     *
     * <p>若当前用户已有相似度 ≥ {@code dedupThreshold} 的有效记忆，则刷新该条记忆的内容与有效期，
     * 避免多次提到“毕业答辩”时生成一堆重复碎片。
     */
    @Transactional
    public UpsertOutcome upsertExtractedMemory(
            Long userId,
            Long sourceInteractionId,
            String rawType,
            String rawContent
    ) {
        if (rawContent == null || rawContent.isBlank()) {
            return UpsertOutcome.SKIPPED;
        }
        String content = rawContent.trim();
        if (content.length() < 4 || content.length() > 200) {
            return UpsertOutcome.SKIPPED;
        }

        String memoryType = AgentMemoryEntity.TYPE_PREFERENCE.equalsIgnoreCase(rawType)
                ? AgentMemoryEntity.TYPE_PREFERENCE
                : AgentMemoryEntity.TYPE_EPISODIC;
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        Optional<String> vectorLiteralOpt = encodeVectorLiteral(content, false);
        if (vectorLiteralOpt.isPresent()) {
            String vectorLiteral = vectorLiteralOpt.get();
            List<MemorySimilarityRow> nearest = memoryRepository.searchSimilarActiveMemories(
                    userId, now, vectorLiteral, 1
            );
            if (!nearest.isEmpty()) {
                MemorySimilarityRow top = nearest.get(0);
                double sim = top.getSimilarity() == null ? 0.0 : top.getSimilarity();
                if (sim >= embeddingProperties.dedupThreshold()) {
                    Optional<AgentMemoryEntity> existingOpt = memoryRepository.findByIdAndUserId(top.getId(), userId);
                    if (existingOpt.isPresent()) {
                        AgentMemoryEntity existing = existingOpt.get();
                        String mergedContent = content.length() >= existing.getContent().length()
                                ? content
                                : existing.getContent();
                        existing.refreshFromExtraction(mergedContent, memoryType, sourceInteractionId, now);
                        memoryRepository.saveAndFlush(existing);
                        // 若内容被更丰富的表述更新，同步刷新向量
                        if (!mergedContent.equals(content)) {
                            encodeVectorLiteral(mergedContent, false)
                                    .ifPresent(v -> memoryRepository.updateEmbedding(existing.getId(), v));
                        } else {
                            memoryRepository.updateEmbedding(existing.getId(), vectorLiteral);
                        }
                        log.info("Merged extracted memory into existing id={} (userId={}, sim={})",
                                existing.getId(), userId, String.format(Locale.ROOT, "%.3f", sim));
                        return UpsertOutcome.MERGED;
                    }
                }
            }
        } else {
            // 向量服务离线时，按规范化文本做兜底精确去重
            String normalizedCandidate = normalizeForDedup(content);
            List<AgentMemoryEntity> existingActive =
                    memoryRepository.findActiveByUserId(userId, now, PageRequest.of(0, 50));
            for (AgentMemoryEntity existing : existingActive) {
                if (normalizeForDedup(existing.getContent()).equals(normalizedCandidate)) {
                    existing.refreshFromExtraction(existing.getContent(), memoryType, sourceInteractionId, now);
                    memoryRepository.saveAndFlush(existing);
                    return UpsertOutcome.MERGED;
                }
            }
        }

        AgentMemoryEntity saved = memoryRepository.saveAndFlush(
                buildEntity(userId, sourceInteractionId, memoryType, content, now)
        );
        vectorLiteralOpt.ifPresent(v -> memoryRepository.updateEmbedding(saved.getId(), v));
        log.info("Auto-extracted new {} memory id={} (userId={}, embedded={})",
                memoryType, saved.getId(), userId, vectorLiteralOpt.isPresent());
        return UpsertOutcome.CREATED;
    }

    /**
     * 对话主链路语义召回：先通过 pgvector 按当前话题检索相关度 ≥ 阈值的 Top-K 记忆，
     * 不足时温和补充未过期的偏好/近期记忆（保证离线或无向量历史数据同样可用）。
     */
    @Transactional(readOnly = true)
    public List<MemorySearchItemResponse> recallForDialogue(Long userId, String queryText, int requestedTopK) {
        int topK = clampTopK(requestedTopK);
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        List<MemorySearchItemResponse> results = new ArrayList<>(topK);
        Set<Long> seenIds = new LinkedHashSet<>();

        Optional<String> queryVectorOpt = encodeVectorLiteral(queryText, true);
        if (queryVectorOpt.isPresent()) {
            List<MemorySimilarityRow> rows = memoryRepository.searchSimilarActiveMemories(
                    userId, now, queryVectorOpt.get(), Math.min(MAX_SEARCH_TOP_K, topK * 2)
            );
            for (MemorySimilarityRow row : rows) {
                if (results.size() >= topK) {
                    break;
                }
                double sim = roundScore(row.getSimilarity());
                if (sim >= embeddingProperties.similarityThreshold() && seenIds.add(row.getId())) {
                    results.add(new MemorySearchItemResponse(
                            row.getId(),
                            row.getMemoryType(),
                            row.getContent(),
                            sim,
                            MemorySearchItemResponse.STRATEGY_VECTOR
                    ));
                }
            }
        }

        // 若向量召回不足（例如向量服务离线、历史记忆尚未向量化或话题偏宽泛），温和补足少量近期/偏好记忆
        if (results.size() < topK) {
            int remaining = topK - results.size();
            List<AgentMemoryEntity> recent = memoryRepository.findActiveByUserId(userId, now, PageRequest.of(0, topK));
            for (AgentMemoryEntity entity : recent) {
                if (remaining <= 0) {
                    break;
                }
                if (seenIds.add(entity.getId())) {
                    results.add(new MemorySearchItemResponse(
                            entity.getId(),
                            entity.getMemoryType(),
                            entity.getContent(),
                            0.0,
                            MemorySearchItemResponse.STRATEGY_RECENT_FALLBACK
                    ));
                    remaining--;
                }
            }
        }

        return results;
    }

    /**
     * 显式语义检索接口（供前端「长期记忆」搜索框与只读工具 {@code query_user_memories} 调用）。
     */
    @Transactional(readOnly = true)
    public List<MemorySearchItemResponse> searchActiveMemories(Long userId, String queryText, int requestedTopK) {
        int topK = clampTopK(requestedTopK);
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        if (queryText != null && !queryText.isBlank()) {
            Optional<String> queryVectorOpt = encodeVectorLiteral(queryText, true);
            if (queryVectorOpt.isPresent()) {
                List<MemorySimilarityRow> rows = memoryRepository.searchSimilarActiveMemories(
                        userId, now, queryVectorOpt.get(), topK
                );
                if (!rows.isEmpty()) {
                    return rows.stream()
                            .map(r -> new MemorySearchItemResponse(
                                    r.getId(),
                                    r.getMemoryType(),
                                    r.getContent(),
                                    roundScore(r.getSimilarity()),
                                    MemorySearchItemResponse.STRATEGY_VECTOR
                            ))
                            .toList();
                }
            }
        }

        // 兜底：关键词为空或尚无向量数据时返回最近有效记忆
        return memoryRepository.findActiveByUserId(userId, now, PageRequest.of(0, topK))
                .stream()
                .map(m -> new MemorySearchItemResponse(
                        m.getId(),
                        m.getMemoryType(),
                        m.getContent(),
                        0.0,
                        MemorySearchItemResponse.STRATEGY_RECENT_FALLBACK
                ))
                .toList();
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
     * 查询当前用户的记忆隐私总开关与 pgvector 向量覆盖概览。
     */
    @Transactional(readOnly = true)
    public MemoryPreferenceResponse getMemoryPreference(Long userId) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("用户不存在"));
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        long activeCount = memoryRepository.findActiveByUserId(userId, now, PageRequest.of(0, MAX_LIST_SIZE)).size();
        long embeddedCount = memoryRepository.countEmbeddedActiveByUserId(userId, now);
        return new MemoryPreferenceResponse(
                user.isMemoryPaused(),
                embeddingGateway.providerName(),
                embeddingGateway.dimension(),
                activeCount,
                embeddedCount
        );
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

    /**
     * 为当前用户尚未生成向量的历史有效记忆执行增量向量化回填。
     */
    @Transactional
    public MemoryReindexResponse reindexMissingEmbeddings(Long userId) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        List<AgentMemoryEntity> missing = memoryRepository.findActiveWithoutEmbedding(userId, now, MAX_LIST_SIZE);
        int updated = 0;
        for (AgentMemoryEntity entity : missing) {
            Optional<String> literalOpt = encodeVectorLiteral(entity.getContent(), false);
            if (literalOpt.isPresent()) {
                memoryRepository.updateEmbedding(entity.getId(), literalOpt.get());
                updated++;
            }
        }
        return new MemoryReindexResponse(missing.size(), updated, embeddingGateway.providerName());
    }

    /**
     * 定时清理已过期的情景记忆（每小时执行一次，防止过期记录长期占据 HNSW 索引空间）。
     */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
    @Transactional
    public int cleanupExpiredMemories() {
        int removed = memoryRepository.deleteExpiredMemories(OffsetDateTime.now(SHANGHAI));
        if (removed > 0) {
            log.info("Cleaned up {} expired episodic memories", removed);
        }
        return removed;
    }

    private void persistEmbeddingQuietly(Long memoryId, String content) {
        encodeVectorLiteral(content, false)
                .ifPresent(literal -> memoryRepository.updateEmbedding(memoryId, literal));
    }

    private Optional<String> encodeVectorLiteral(String text, boolean queryMode) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            Optional<float[]> vecOpt = queryMode
                    ? embeddingGateway.embedQuery(text)
                    : embeddingGateway.embedDocument(text);
            if (vecOpt.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(VectorLiteralCodec.toPgVectorLiteral(vecOpt.get(), embeddingGateway.dimension()));
        } catch (Exception ex) {
            log.warn("Embedding encoding skipped (provider={}): {}", embeddingGateway.providerName(), ex.getMessage());
            return Optional.empty();
        }
    }

    private String normalizeMemoryType(String rawType) {
        String normalized = rawType == null || rawType.isBlank()
                ? AgentMemoryEntity.TYPE_PREFERENCE
                : rawType.trim().toLowerCase(Locale.ROOT);
        if (!AgentMemoryEntity.TYPE_PREFERENCE.equals(normalized)
                && !AgentMemoryEntity.TYPE_EPISODIC.equals(normalized)) {
            throw ApiException.badRequest("不支持的 memory_type，可选值: preference / episodic");
        }
        return normalized;
    }

    private AgentMemoryEntity buildEntity(
            Long userId,
            Long interactionId,
            String memoryType,
            String content,
            OffsetDateTime now
    ) {
        return AgentMemoryEntity.TYPE_PREFERENCE.equals(memoryType)
                ? AgentMemoryEntity.preference(userId, interactionId, content, now)
                : AgentMemoryEntity.episodic(userId, interactionId, content, now);
    }

    private int clampTopK(int requestedTopK) {
        int base = requestedTopK > 0 ? requestedTopK : embeddingProperties.recallTopK();
        return Math.max(1, Math.min(MAX_SEARCH_TOP_K, base));
    }

    private double roundScore(Double raw) {
        if (raw == null || !Double.isFinite(raw)) {
            return 0.0;
        }
        return Math.round(raw * 1000.0) / 1000.0;
    }

    private String normalizeForDedup(String text) {
        return text == null ? "" : text.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s，。！？、；：,.!?;:]+", "");
    }
}

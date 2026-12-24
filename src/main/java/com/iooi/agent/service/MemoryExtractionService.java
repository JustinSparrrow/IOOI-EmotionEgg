package com.iooi.agent.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.embedding.EmbeddingProperties;
import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.llm.LlmGateway;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * 对话后异步长期记忆提炼引擎（绝不阻塞主对话或 SSE 推送）。
 *
 * <p>工程设计要点：
 * <ul>
 *   <li><b>外置 Prompt 模板零硬编码</b>：从 {@code classpath:prompts/memory-extractor.txt} 加载提炼规则；</li>
 *   <li><b>严格尊重隐私开关</b>：执行前实时复查 {@code users.memory_paused}，同时内置手机号/身份证/密码脱敏拒存护栏；</li>
 *   <li><b>双模兼容</b>：在线模式下调用 {@link LlmGateway#completeJsonPrompt} 精准结构化提炼，
 *       离线 Stub 模式下自动启用轻量规则提炼器，确保零 API Key 也能完整体验“聊完自动记住”；</li>
 *   <li><b>语义去重落库</b>：委托 {@link AgentMemoryService#upsertExtractedMemory} 向量化并自动合并相似记忆。</li>
 * </ul>
 */
@Service
public class MemoryExtractionService {

    private static final Logger log = LoggerFactory.getLogger(MemoryExtractionService.class);
    private static final String EXTRACTOR_PROMPT_PATH = "prompts/memory-extractor.txt";
    private static final int MAX_MEMORIES_PER_TURN = 2;

    // 隐私最小化护栏：禁止将手机号、身份证号、密码/验证码类敏感信息自动沉淀进长期记忆
    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "(1[3-9]\\d{9})|(\\d{17}[\\dXx])|(密码|口令|验证码|银行卡|支付密码|身份证)"
    );

    private static final List<String> PREFERENCE_MARKERS = List.of(
            "我喜欢", "我爱吃", "我爱喝", "我最喜欢", "我平时喜欢", "我讨厌", "我不喜欢", "我害怕", "我最怕", "我对", "我习惯"
    );
    private static final List<String> EPISODIC_MARKERS = List.of(
            "明天", "后天", "这周", "下周", "下个月", "最近在", "准备", "答辩", "考试", "面试", "出差", "体检", "比赛", "截止"
    );

    private final LlmGateway llmGateway;
    private final AgentMemoryService memoryService;
    private final UserRepository userRepository;
    private final EmbeddingProperties embeddingProperties;
    private final ObjectMapper objectMapper;
    private final String extractorPrompt;

    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "iooi-memory-extractor");
        t.setDaemon(true);
        return t;
    });

    public MemoryExtractionService(
            LlmGateway llmGateway,
            AgentMemoryService memoryService,
            UserRepository userRepository,
            EmbeddingProperties embeddingProperties,
            ObjectMapper objectMapper
    ) {
        this.llmGateway = llmGateway;
        this.memoryService = memoryService;
        this.userRepository = userRepository;
        this.embeddingProperties = embeddingProperties;
        this.objectMapper = objectMapper;
        this.extractorPrompt = loadPromptTemplate();
    }

    /**
     * 异步投递一轮已完成对话的记忆提炼任务（立即返回，不增加主链路延迟）。
     */
    public void extractAsync(
            Long userId,
            Long interactionId,
            String userText,
            String emotionLabel,
            String assistantReply
    ) {
        if (!embeddingProperties.autoExtractEnabled()) {
            return;
        }
        if (userId == null || userText == null || userText.isBlank()) {
            return;
        }
        executor.submit(() -> {
            try {
                extractAndSave(userId, interactionId, userText, emotionLabel, assistantReply);
            } catch (Exception ex) {
                log.warn("Async memory extraction failed (userId={}, interactionId={}): {}",
                        userId, interactionId, ex.getMessage());
            }
        });
    }

    /**
     * 同步执行一次记忆提炼与语义去重落库（同时供异步工作线程与单元测试调用）。
     *
     * @return 成功新增或合并的记忆条数
     */
    public int extractAndSave(
            Long userId,
            Long interactionId,
            String userText,
            String emotionLabel,
            String assistantReply
    ) {
        if (!embeddingProperties.autoExtractEnabled() || userId == null || userText == null || userText.isBlank()) {
            return 0;
        }

        // 执行前再次校验用户隐私总开关，确保用户刚关闭记忆开关时绝不写入
        boolean memoryPaused = userRepository.findById(userId)
                .map(UserEntity::isMemoryPaused)
                .orElse(true);
        if (memoryPaused) {
            return 0;
        }

        String trimmedUserText = userText.trim();
        if (trimmedUserText.length() < 4 || containsSensitiveData(trimmedUserText)) {
            return 0;
        }

        List<ExtractedCandidate> candidates = extractCandidates(trimmedUserText, emotionLabel, assistantReply);
        int persisted = 0;
        for (ExtractedCandidate candidate : candidates) {
            if (persisted >= MAX_MEMORIES_PER_TURN) {
                break;
            }
            if (candidate == null || candidate.content() == null || candidate.content().isBlank()) {
                continue;
            }
            String cleanContent = candidate.content().trim();
            if (cleanContent.length() < 4 || containsSensitiveData(cleanContent)) {
                continue;
            }
            AgentMemoryService.UpsertOutcome outcome = memoryService.upsertExtractedMemory(
                    userId, interactionId, candidate.memoryType(), cleanContent
            );
            if (outcome != AgentMemoryService.UpsertOutcome.SKIPPED) {
                persisted++;
            }
        }
        return persisted;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private List<ExtractedCandidate> extractCandidates(String userText, String emotionLabel, String assistantReply) {
        if (!"stub".equalsIgnoreCase(llmGateway.providerName())) {
            String userPayload = buildExtractionInput(userText, emotionLabel, assistantReply);
            Optional<String> rawJson = llmGateway.completeJsonPrompt(extractorPrompt, userPayload, 0.2);
            if (rawJson.isPresent()) {
                return parseJsonCandidates(rawJson.get());
            }
        }
        return extractByLightweightRules(userText, emotionLabel);
    }

    private String buildExtractionInput(String userText, String emotionLabel, String assistantReply) {
        String safeEmotion = (emotionLabel == null || emotionLabel.isBlank()) ? "neutral" : emotionLabel.trim();
        String safeReply = assistantReply == null ? "" : assistantReply.trim();
        if (safeReply.length() > 260) {
            safeReply = safeReply.substring(0, 260) + "…";
        }
        return "【用户原话】" + userText + "\n"
                + "【识别情绪】" + safeEmotion + "\n"
                + "【小人回应摘要】" + safeReply;
    }

    private List<ExtractedCandidate> parseJsonCandidates(String json) {
        try {
            ExtractionResponse parsed = objectMapper.readValue(json, ExtractionResponse.class);
            if (parsed == null || parsed.memories() == null) {
                return List.of();
            }
            List<ExtractedCandidate> valid = new ArrayList<>();
            for (ExtractedCandidate item : parsed.memories()) {
                if (item == null || item.content() == null || item.content().isBlank()) {
                    continue;
                }
                String type = AgentMemoryEntity.TYPE_PREFERENCE.equalsIgnoreCase(item.memoryType())
                        ? AgentMemoryEntity.TYPE_PREFERENCE
                        : AgentMemoryEntity.TYPE_EPISODIC;
                valid.add(new ExtractedCandidate(type, item.content().trim()));
                if (valid.size() >= MAX_MEMORIES_PER_TURN) {
                    break;
                }
            }
            return valid;
        } catch (Exception ex) {
            log.warn("Failed to parse memory extractor JSON output: {}", ex.getMessage());
            return List.of();
        }
    }

    /**
     * Stub 离线模式或大模型临时不可用时的轻量规则提炼兜底：
     * 仅提取明确的个人偏好表达或带时间/事件节点的近况，绝不胡乱记录普通寒暄。
     */
    List<ExtractedCandidate> extractByLightweightRules(String userText, String emotionLabel) {
        String compact = userText.replaceAll("\\s+", " ").trim();
        if (compact.length() < 6) {
            return List.of();
        }
        String normalizedFact = compact.startsWith("我") ? "用户" + compact.substring(1) : "用户提到：" + compact;
        if (normalizedFact.length() > 60) {
            normalizedFact = normalizedFact.substring(0, 60) + "…";
        }

        for (String marker : PREFERENCE_MARKERS) {
            if (compact.contains(marker)) {
                return List.of(new ExtractedCandidate(AgentMemoryEntity.TYPE_PREFERENCE, normalizedFact));
            }
        }
        for (String marker : EPISODIC_MARKERS) {
            if (compact.contains(marker)) {
                String suffix = (emotionLabel != null && !emotionLabel.isBlank() && !"neutral".equalsIgnoreCase(emotionLabel))
                        ? "（情绪:" + emotionLabel.toLowerCase(Locale.ROOT) + "）"
                        : "";
                return List.of(new ExtractedCandidate(AgentMemoryEntity.TYPE_EPISODIC, normalizedFact + suffix));
            }
        }
        return List.of();
    }

    private boolean containsSensitiveData(String text) {
        return SENSITIVE_PATTERN.matcher(text).find();
    }

    private String loadPromptTemplate() {
        ClassPathResource resource = new ClassPathResource(EXTRACTOR_PROMPT_PATH);
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load memory extractor prompt: " + EXTRACTOR_PROMPT_PATH, ex);
        }
    }

    record ExtractionResponse(List<ExtractedCandidate> memories) {}

    record ExtractedCandidate(
            @JsonProperty("memory_type") String memoryType,
            String content
    ) {}
}

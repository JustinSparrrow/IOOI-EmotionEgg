package com.iooi.agent.service;

import com.iooi.agent.entity.AgentMemoryEntity;
import com.iooi.agent.entity.AgentToolCallEntity;
import com.iooi.agent.repository.AgentMemoryRepository;
import com.iooi.agent.service.AgentSessionLeaseManager.ToolAuditRecord;
import com.iooi.emotion.entity.EmotionInteractionEntity;
import com.iooi.emotion.repository.EmotionInteractionRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.data.domain.PageRequest;

/**
 * 供 Spring AI 在线对话按需调用的只读工具集（每轮对话独立实例化，强绑定当前 {@code userId}）。
 *
 * <p>安全与隐私双保障：
 * <ul>
 *   <li>{@code userId} 由后端闭包注入，大模型既看不到也不能修改，彻底杜绝 Prompt 注入导致的跨用户越权查数；</li>
 *   <li>所有工具严格只读，每次调用自动计时并把脱敏审计条目写入 {@code auditLog}（仅记名称/状态/耗时）。</li>
 * </ul>
 */
public class AgentReadOnlyTools {

    public static final String TOOL_RECENT_EMOTIONS = "query_recent_emotions";
    public static final String TOOL_USER_MEMORIES = "query_user_memories";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final Long userId;
    private final boolean memoryPaused;
    private final EmotionInteractionRepository emotionRepository;
    private final AgentMemoryRepository memoryRepository;
    private final List<ToolAuditRecord> auditLog = new CopyOnWriteArrayList<>();

    public AgentReadOnlyTools(
            Long userId,
            boolean memoryPaused,
            EmotionInteractionRepository emotionRepository,
            AgentMemoryRepository memoryRepository
    ) {
        this.userId = userId;
        this.memoryPaused = memoryPaused;
        this.emotionRepository = emotionRepository;
        this.memoryRepository = memoryRepository;
    }

    @Tool(name = TOOL_RECENT_EMOTIONS, description = "查询当前用户最近 5 条历史情绪交互记录（按时间倒序），用于回答近期情绪变化问题")
    public String queryRecentEmotions() {
        long startNs = System.nanoTime();
        try {
            List<EmotionInteractionEntity> rows = emotionRepository
                    .findByUserIdOrderByOccurredAtDescIdDesc(userId, PageRequest.of(0, 5))
                    .getContent();
            String result;
            if (rows.isEmpty()) {
                result = "暂无历史情绪记录。";
            } else {
                StringBuilder sb = new StringBuilder();
                for (EmotionInteractionEntity row : rows) {
                    String time = row.getOccurredAt().atZoneSameInstant(SHANGHAI).format(TIME_FMT);
                    sb.append(String.format("[%s] 情绪=%s 内容=%s\n", time, row.getEmotionLabel(), row.getText()));
                }
                result = sb.toString().trim();
            }
            recordAudit(TOOL_RECENT_EMOTIONS, AgentToolCallEntity.STATUS_OK, startNs);
            return result;
        } catch (Exception ex) {
            recordAudit(TOOL_RECENT_EMOTIONS, AgentToolCallEntity.STATUS_ERROR, startNs);
            return "查询近期情绪记录失败。";
        }
    }

    @Tool(name = TOOL_USER_MEMORIES, description = "查询当前用户未过期的长期偏好与情景记忆，帮助给出更贴心的陪伴回应")
    public String queryUserMemories() {
        long startNs = System.nanoTime();
        try {
            if (memoryPaused) {
                recordAudit(TOOL_USER_MEMORIES, AgentToolCallEntity.STATUS_OK, startNs);
                return "用户已开启记忆隐私暂停，当前不可读取长期记忆。";
            }
            List<AgentMemoryEntity> memories = memoryRepository.findActiveByUserId(
                    userId, OffsetDateTime.now(SHANGHAI), PageRequest.of(0, 5)
            );
            String result;
            if (memories.isEmpty()) {
                result = "暂无长期记忆。";
            } else {
                StringBuilder sb = new StringBuilder();
                for (AgentMemoryEntity m : memories) {
                    sb.append("- ").append(m.getContent()).append("\n");
                }
                result = sb.toString().trim();
            }
            recordAudit(TOOL_USER_MEMORIES, AgentToolCallEntity.STATUS_OK, startNs);
            return result;
        } catch (Exception ex) {
            recordAudit(TOOL_USER_MEMORIES, AgentToolCallEntity.STATUS_ERROR, startNs);
            return "查询用户记忆失败。";
        }
    }

    /**
     * 获取本轮对话过程中已触发的脱敏工具审计记录。
     */
    public List<ToolAuditRecord> getAuditRecords() {
        return List.copyOf(auditLog);
    }

    private void recordAudit(String toolName, String status, long startNs) {
        int durationMs = (int) Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        auditLog.add(new ToolAuditRecord(toolName, status, durationMs));
    }
}

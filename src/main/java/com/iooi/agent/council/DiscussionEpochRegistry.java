package com.iooi.agent.council;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * 内存级实时会话代次（Epoch）注册表，用于 Barge-In 语音随时打断的毫秒级取消感知。
 *
 * <p>数据库 {@code agent_sessions.lease_version} 负责持久化与 Fencing 兜底，
 * 本注册表负责让旧代次的 SSE 流在每个小人节点间隙零数据库开销地秒级感知「已被用户新插话抢占」，
 * 立刻停止后续大模型调用以节省额度与带宽。
 */
@Component
public class DiscussionEpochRegistry {

    private final ConcurrentHashMap<Long, AtomicLong> activeEpochs = new ConcurrentHashMap<>();

    /**
     * 登记会话最新代次（仅向上推进，防止并发乱序回退）。
     */
    public void advance(Long sessionId, long newEpoch) {
        activeEpochs.computeIfAbsent(sessionId, id -> new AtomicLong(0L))
                .accumulateAndGet(newEpoch, Math::max);
    }

    /**
     * 判断指定代次是否仍是当前会话的最新有效代次。
     */
    public boolean isCurrent(Long sessionId, long epoch) {
        AtomicLong current = activeEpochs.get(sessionId);
        return current == null || current.get() <= epoch;
    }

    /**
     * 获取当前会话的最新代次编号。
     */
    public long currentEpoch(Long sessionId) {
        AtomicLong current = activeEpochs.get(sessionId);
        return current == null ? 0L : current.get();
    }
}

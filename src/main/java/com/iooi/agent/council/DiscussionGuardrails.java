package com.iooi.agent.council;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 多智能体讨论的「程序级确定性硬锁」（不依赖 Prompt 自觉，代码层强制兜底）。
 *
 * <p>三道工程硬锁：
 * <ol>
 *   <li><b>步数硬上限（{@value #HARD_MAX_SPEAKERS}）</b>：无论配置或请求传多大，单轮最多接力 3 位小人，杜绝自嗨死循环与额度雪崩；</li>
 *   <li><b>防“左脚踩右脚”复读检测</b>：使用中文字符 2-gram Jaccard 相似度 + 奉承套话检测，
 *       如果后一位小人几乎在复读前一位的话，代码层直接判为无效复读并触发纠正/兜底；</li>
 *   <li><b>长度防失控</b>：单条语音台词超出合理播报长度时在标点处柔和截断，防止树莓派一口气念两分钟。</li>
 * </ol>
 */
@Component
public class DiscussionGuardrails {

    public static final int HARD_MAX_SPEAKERS = 3;
    public static final double SIMILARITY_THRESHOLD = 0.55;
    public static final int MAX_SPOKEN_CHARS = 120;

    private static final List<String> SYCOPHANCY_OPENERS = List.of(
            "你说得太对了", "完全同意你说的", "说得太好了", "我也是这么觉得的"
    );

    /**
     * 强制把每轮小人发言数钳制在 {@code [1, HARD_MAX_SPEAKERS]} 安全区间。
     */
    public static int clampSpeakerCount(int requested) {
        return Math.max(1, Math.min(HARD_MAX_SPEAKERS, requested));
    }

    /**
     * 判断后一位小人的发言是否落入了「左脚踩右脚 / 复读机」陷阱。
     *
     * @param previousReplies 本轮前面小人已说出的台词列表
     * @param candidateReply  当前小人刚生成的台词
     * @return {@code true} 表示高度雷同或纯奉承复读，需要拦截重生成或走差异化兜底
     */
    public boolean isRepetitiveOrSycophantic(List<String> previousReplies, String candidateReply) {
        if (candidateReply == null || candidateReply.isBlank() || previousReplies == null || previousReplies.isEmpty()) {
            return false;
        }
        String cleanCandidate = stripPunctuation(candidateReply);
        if (cleanCandidate.length() < 4) {
            return true;
        }

        // 1. 检测纯奉承套话且整体极短无新信息
        for (String opener : SYCOPHANCY_OPENERS) {
            if (cleanCandidate.startsWith(stripPunctuation(opener)) && cleanCandidate.length() <= 20) {
                return true;
            }
        }

        // 2. 与前面任意一位小人的 2-gram Jaccard 重叠度超过阈值 -> 判定为复读
        Set<String> candidateBigrams = toBigrams(cleanCandidate);
        for (String prev : previousReplies) {
            if (prev == null || prev.isBlank()) {
                continue;
            }
            Set<String> prevBigrams = toBigrams(stripPunctuation(prev));
            if (jaccard(prevBigrams, candidateBigrams) >= SIMILARITY_THRESHOLD) {
                return true;
            }
        }
        return false;
    }

    /**
     * 裁剪过长回复，确保树莓派语音播报节奏紧凑自然。
     */
    public String enforceSpokenLength(String reply) {
        if (reply == null) {
            return "";
        }
        String trimmed = reply.trim();
        if (trimmed.length() <= MAX_SPOKEN_CHARS) {
            return trimmed;
        }
        return trimmed.substring(0, MAX_SPOKEN_CHARS - 1) + "…";
    }

    private String stripPunctuation(String text) {
        return text.replaceAll("[\\s\\p{P}～~]", "");
    }

    private Set<String> toBigrams(String clean) {
        Set<String> set = new HashSet<>();
        if (clean.length() <= 1) {
            if (!clean.isEmpty()) {
                set.add(clean);
            }
            return set;
        }
        for (int i = 0; i < clean.length() - 1; i++) {
            set.add(clean.substring(i, i + 2));
        }
        return set;
    }

    private double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        int intersection = 0;
        for (String item : a) {
            if (b.contains(item)) {
                intersection++;
            }
        }
        int union = a.size() + b.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }
}

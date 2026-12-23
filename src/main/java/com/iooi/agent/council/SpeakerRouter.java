package com.iooi.agent.council;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 零硬编码的发言接力路由器：基于 {@link AgentRosterLoader} 配置动态规划本轮小人发言序列。
 *
 * <p>确定性路由优先级（毫秒级纯 Java，零额外 LLM 延迟）：
 * <ol>
 *   <li><b>语音点名最高优先</b>：若用户话语（如树莓派 ASR 识别文本）中命中了某角色的 {@code name} 或 {@code aliases}
 *       （例如喊了“乐乐你别劝了”），直接由该角色 1 号开口接招；</li>
 *   <li><b>情绪主责路由</b>：未点名时，按归一化后的情绪标签匹配配置中 {@code primary_emotions} 的主发言人；</li>
 *   <li><b>互补视角接力</b>：依据主发言人的 {@code followup_ids} 选出不同立场的接力搭档，
 *       总发言数严格受 {@link DiscussionGuardrails#HARD_MAX_SPEAKERS} 硬锁限制。</li>
 * </ol>
 */
@Component
public class SpeakerRouter {

    private final AgentRosterLoader rosterLoader;

    public SpeakerRouter(AgentRosterLoader rosterLoader) {
        this.rosterLoader = rosterLoader;
    }

    /**
     * 规划本轮参与讨论的小人顺序列表。
     *
     * @param userText           用户本轮语音/文字内容
     * @param normalizedEmotion  归一化后的 7 类情绪标签
     * @param preferredSpeakerId 可选显式点名角色 ID（如前端点击小人头像），优先级最高
     * @param requestedCount     期望发言人数（null 时取花名册默认值；始终受代码硬锁上限约束）
     */
    public List<AgentPersonaProfile> planSpeakers(
            String userText,
            String normalizedEmotion,
            String preferredSpeakerId,
            Integer requestedCount
    ) {
        int limit = DiscussionGuardrails.clampSpeakerCount(
                requestedCount == null ? rosterLoader.getMaxSpeakersPerTurn() : requestedCount
        );

        AgentPersonaProfile lead = resolveLeadSpeaker(userText, normalizedEmotion, preferredSpeakerId);
        Set<String> pickedIds = new LinkedHashSet<>();
        List<AgentPersonaProfile> lineup = new ArrayList<>(limit);
        lineup.add(lead);
        pickedIds.add(lead.id());

        // 按配置的互补搭档顺序补齐接力小人
        for (String followupId : lead.followupIds()) {
            if (lineup.size() >= limit) {
                break;
            }
            rosterLoader.findById(followupId).ifPresent(candidate -> {
                if (pickedIds.add(candidate.id())) {
                    lineup.add(candidate);
                }
            });
        }

        // 若配置里搭档数不足，兜底从花名册剩余角色补齐
        for (AgentPersonaProfile candidate : rosterLoader.getAllRoles()) {
            if (lineup.size() >= limit) {
                break;
            }
            if (pickedIds.add(candidate.id())) {
                lineup.add(candidate);
            }
        }
        return List.copyOf(lineup);
    }

    private AgentPersonaProfile resolveLeadSpeaker(
            String userText,
            String normalizedEmotion,
            String preferredSpeakerId
    ) {
        // 1. 显式点名角色 ID
        Optional<AgentPersonaProfile> explicit = rosterLoader.findById(preferredSpeakerId);
        if (explicit.isPresent()) {
            return explicit.get();
        }

        // 2. 语音/文本自然点名匹配（扫描花名册 name 与 aliases，无任何硬编码角色名）
        if (userText != null && !userText.isBlank()) {
            String lowerText = userText.toLowerCase(Locale.ROOT);
            for (AgentPersonaProfile role : rosterLoader.getAllRoles()) {
                if (matchesMention(lowerText, role)) {
                    return role;
                }
            }
        }

        // 3. 按当前情绪匹配主责小人
        String emo = normalizedEmotion == null ? "neutral" : normalizedEmotion.trim().toLowerCase(Locale.ROOT);
        for (AgentPersonaProfile role : rosterLoader.getAllRoles()) {
            if (role.primaryEmotions().contains(emo)) {
                return role;
            }
        }

        // 4. 兜底返回花名册首位角色
        return rosterLoader.getAllRoles().get(0);
    }

    private boolean matchesMention(String lowerText, AgentPersonaProfile role) {
        if (lowerText.contains(role.name().toLowerCase(Locale.ROOT))) {
            return true;
        }
        for (String alias : role.aliases()) {
            if (!alias.isBlank() && lowerText.contains(alias.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}

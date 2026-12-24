package com.iooi.agent.council;

import static org.assertj.core.api.Assertions.assertThat;

import com.iooi.agent.llm.HardwareAssetWhitelist;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Step 3.1 单元测试：验证零硬编码《头脑特工队》配置加载、语音点名与接力路由、以及代码级确定性硬锁。
 */
class AgentCouncilFoundationTest {

    private final AgentRosterLoader rosterLoader = new AgentRosterLoader();
    private final SpeakerRouter speakerRouter = new SpeakerRouter(rosterLoader);
    private final DiscussionGuardrails guardrails = new DiscussionGuardrails();

    @Test
    void loadsInsideOutRosterAndPersonasFromExternalFiles() {
        assertThat(rosterLoader.getMaxSpeakersPerTurn()).isEqualTo(2);
        assertThat(rosterLoader.getAllRoles()).hasSize(5);
        assertThat(rosterLoader.findById("disgust")).isPresent();
        assertThat(rosterLoader.getRenderedBaseRules()).contains("anim_happy_jump").contains("JSON");

        for (AgentPersonaProfile role : rosterLoader.getAllRoles()) {
            assertThat(role.personaPrompt()).isNotBlank();
            assertThat(HardwareAssetWhitelist.isAllowed(role.defaultAsset())).isTrue();
            assertThat(role.voice().voiceId()).isNotBlank();
            assertThat(role.ledColor()).startsWith("#");
        }

        // 乐乐偏活泼(0.85)，怕怕偏谨慎(0.45)
        assertThat(rosterLoader.findById("joy").orElseThrow().temperature()).isEqualTo(0.85);
        assertThat(rosterLoader.findById("fear").orElseThrow().temperature()).isEqualTo(0.45);
    }

    @Test
    void speakerRouterPrioritizesVoiceMentionThenEmotionAndEnforcesHardMaxCap() {
        // 1. 树莓派语音识别到“乐乐”点名 -> 即使情绪是 sad，也由乐乐 1 号接话，忧忧 2 号接力
        List<AgentPersonaProfile> mentioned = speakerRouter.planSpeakers(
                "乐乐你别劝我了，我 PPT 还没做完呢！", "sad", null, null
        );
        assertThat(mentioned).extracting(AgentPersonaProfile::id).containsExactly("joy", "sadness");

        // 2. 未点名时按情绪路由：sad -> 忧忧先共情 + 乐乐接力互补
        List<AgentPersonaProfile> sadLineup = speakerRouter.planSpeakers(
                "今天写代码好累呀", "sad", null, null
        );
        assertThat(sadLineup).extracting(AgentPersonaProfile::id).containsExactly("sadness", "joy");

        // 3. 未点名时 fear -> 怕怕先排雷 + 乐乐接力
        List<AgentPersonaProfile> fearLineup = speakerRouter.planSpeakers(
                "明天答辩好紧张，有页数据算错了", "fear", null, null
        );
        assertThat(fearLineup).extracting(AgentPersonaProfile::id).containsExactly("fear", "joy");

        // 4. 请求 99 个小人也会被代码硬锁截断为最多 3 位（HARD_MAX_SPEAKERS = 3）
        List<AgentPersonaProfile> capped = speakerRouter.planSpeakers("你好", "happy", null, 99);
        assertThat(capped).hasSize(DiscussionGuardrails.HARD_MAX_SPEAKERS);
    }

    @Test
    void guardrailsCatchRepetitiveOrSycophanticRepliesAndAllowDistinctPerspectives() {
        String firstReply = "先别慌，咱们先把明天答辩算错的那页数据核对一遍，心里就踏实了！";

        // 1. 复读机（左脚踩右脚高度雷同）-> 硬拦截
        String copycat = "别慌，咱们先把明天答辩算错的那页数据核对一遍，心里就会踏实很多！";
        assertThat(guardrails.isRepetitiveOrSycophantic(List.of(firstReply), copycat)).isTrue();

        // 2. 纯奉承空话 -> 硬拦截
        assertThat(guardrails.isRepetitiveOrSycophantic(List.of(firstReply), "你说得太对了，确实是这样！")).isTrue();

        // 3. 真正不同立场的反驳/补充（忧忧替疲惫的用户说话）-> 放行！
        String distinctPerspective = "怕怕先慢一点呀，TA 都熬到半夜了，先喝口水缓两分钟再核对也不迟。";
        assertThat(guardrails.isRepetitiveOrSycophantic(List.of(firstReply), distinctPerspective)).isFalse();

        // 4. 超长台词截断保护
        String tooLong = "啊".repeat(200);
        assertThat(guardrails.enforceSpokenLength(tooLong)).hasSize(DiscussionGuardrails.MAX_SPOKEN_CHARS);
    }
}

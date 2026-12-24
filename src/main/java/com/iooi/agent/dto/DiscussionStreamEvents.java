package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.council.AgentPersonaProfile;
import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.agent.dto.AgentTurnResponse.ToolCallItem;
import java.util.List;

/**
 * 多小人 SSE 讨论流的全部事件载荷定义（同时供网页剧场与树莓派 Python 客户端消费）。
 */
public final class DiscussionStreamEvents {

    private DiscussionStreamEvents() {
    }

    /**
     * 事件 0 ({@code asr_result})：语音输入时，第一时间返回转写出的文字与声学情绪识别结果。
     */
    public record AsrResultEvent(
            String text,
            @JsonProperty("emotion_label") String emotionLabel,
            double confidence,
            String engine
    ) {}

    /**
     * 事件 1 ({@code session_started})：通知前端/树莓派本次讨论的代次号与计划上场小人顺序。
     */
    public record SessionStartedEvent(
            long epoch,
            @JsonProperty("session_id") Long sessionId,
            @JsonProperty("interaction_id") Long interactionId,
            @JsonProperty("planned_speakers") List<String> plannedSpeakers
    ) {}

    /**
     * 事件 1b ({@code memories_recalled})：本轮通过 pgvector 语义检索唤醒的长期记忆列表（供前端展示与调试）。
     */
    public record MemoriesRecalledEvent(
            long epoch,
            List<MemorySearchItemResponse> memories
    ) {}

    /**
     * 事件 2 ({@code speaker_turn})：单条小人发言 + 树莓派一体化硬件演出指令（灯色、动画、TTS 音色）。
     */
    public record SpeakerTurnEvent(
            long epoch,
            @JsonProperty("turn_index") int turnIndex,
            @JsonProperty("speaker_id") String speakerId,
            @JsonProperty("speaker_name") String speakerName,
            String text,
            String tone,
            @JsonProperty("asset_id") String assetId,
            @JsonProperty("led_color") String ledColor,
            VoiceCue voice,
            boolean degraded,
            String reason
    ) {
        public record VoiceCue(
                @JsonProperty("voice_id") String voiceId,
                double speed,
                String pitch
        ) {
            public static VoiceCue from(VoiceProfile profile) {
                return new VoiceCue(profile.voiceId(), profile.speed(), profile.pitch());
            }
        }
    }

    /**
     * 事件 2b ({@code speaker_audio})：与对应 {@code speaker_turn} 绑定的合成语音（Base64 音频，供前端/树莓派排队播放）。
     */
    public record SpeakerAudioEvent(
            long epoch,
            @JsonProperty("turn_index") int turnIndex,
            @JsonProperty("speaker_id") String speakerId,
            @JsonProperty("content_type") String contentType,
            @JsonProperty("audio_base64") String audioBase64,
            String engine
    ) {}

    /**
     * 事件 3 ({@code discussion_done})：本轮讨论自然交回话筒给用户并完成落库审计。
     */
    public record DiscussionDoneEvent(
            long epoch,
            @JsonProperty("run_id") Long runId,
            String status,
            String reason,
            int steps,
            List<ToolCallItem> tools
    ) {}

    /**
     * 事件 4 ({@code discussion_interrupted})：本轮中途被用户新插话（更高 Epoch）抢占中止。
     */
    public record DiscussionInterruptedEvent(
            long epoch,
            @JsonProperty("superseded_by") long supersededBy,
            @JsonProperty("spoken_count") int spokenCount
    ) {}

    /**
     * 角色花名册对外展示项（供 {@code GET /api/agent/roster} 返回，前端零硬编码角色名）。
     */
    public record RosterRoleView(
            String id,
            String name,
            List<String> aliases,
            @JsonProperty("led_color") String ledColor,
            @JsonProperty("default_asset") String defaultAsset,
            String tone,
            double temperature,
            SpeakerTurnEvent.VoiceCue voice,
            @JsonProperty("has_reference_audio") boolean hasReferenceAudio
    ) {
        public static RosterRoleView from(AgentPersonaProfile role) {
            boolean hasRef = role.voice().referenceAudio() != null && !role.voice().referenceAudio().isBlank();
            return new RosterRoleView(
                    role.id(),
                    role.name(),
                    role.aliases(),
                    role.ledColor(),
                    role.defaultAsset(),
                    role.tone(),
                    role.temperature(),
                    SpeakerTurnEvent.VoiceCue.from(role.voice()),
                    hasRef
            );
        }
    }
}

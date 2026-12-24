package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.council.AgentPersonaProfile;
import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Agent 管理界面使用的角色增删改与全局配置 DTO。
 */
public final class AgentRosterAdminDtos {

    private AgentRosterAdminDtos() {
    }

    /**
     * 新增或编辑一个 Agent 角色的请求体。
     */
    public record UpsertRoleRequest(
            @NotBlank(message = "角色 id 不能为空")
            @Size(min = 2, max = 32, message = "角色 id 长度须在 2~32 之间")
            String id,

            @NotBlank(message = "角色名称 name 不能为空")
            @Size(max = 32, message = "角色名称不能超过 32 字符")
            String name,

            List<String> aliases,

            @JsonProperty("persona_prompt")
            @NotBlank(message = "人设 Prompt 不能为空")
            @Size(max = 4000, message = "人设 Prompt 不能超过 4000 字符")
            String personaPrompt,

            @DecimalMin(value = "0.0", message = "temperature 最小为 0.0")
            @DecimalMax(value = "1.5", message = "temperature 最大为 1.5")
            Double temperature,

            @JsonProperty("led_color")
            String ledColor,

            @JsonProperty("default_asset")
            @NotBlank(message = "default_asset 不能为空")
            String defaultAsset,

            String tone,

            VoiceInput voice,

            @JsonProperty("primary_emotions")
            List<String> primaryEmotions,

            @JsonProperty("followup_ids")
            List<String> followupIds
    ) {
        public record VoiceInput(
                @JsonProperty("voice_id") String voiceId,
                Double speed,
                String pitch,
                @JsonProperty("reference_audio") String referenceAudio
        ) {}

        public AgentPersonaProfile toProfile(String overrideId) {
            String effectiveId = overrideId == null ? id : overrideId;
            VoiceProfile vp = voice == null
                    ? new VoiceProfile("zh-CN-XiaoxiaoNeural", 1.0, "0st", "")
                    : new VoiceProfile(
                            voice.voiceId(),
                            voice.speed() == null ? 1.0 : voice.speed(),
                            voice.pitch(),
                            voice.referenceAudio()
                    );
            return new AgentPersonaProfile(
                    effectiveId,
                    name,
                    aliases == null ? List.of() : aliases,
                    personaPrompt,
                    temperature == null ? 0.7 : temperature,
                    ledColor,
                    defaultAsset,
                    tone,
                    vp,
                    primaryEmotions == null ? List.of() : primaryEmotions,
                    followupIds == null ? List.of() : followupIds
            );
        }
    }

    /**
     * 更新全局花名册设置（默认接力人数 + 全体共享规则）。
     */
    public record RosterSettingsRequest(
            @JsonProperty("max_speakers_per_turn")
            Integer maxSpeakersPerTurn,

            @JsonProperty("base_rules")
            @Size(max = 6000, message = "共享底线规则不能超过 6000 字符")
            String baseRules
    ) {}

    /**
     * 管理界面加载的完整角色配置详情（包含完整 persona_prompt 与是否有克隆样本标记）。
     */
    public record RoleAdminDetail(
            String id,
            String name,
            List<String> aliases,
            @JsonProperty("persona_prompt") String personaPrompt,
            double temperature,
            @JsonProperty("led_color") String ledColor,
            @JsonProperty("default_asset") String defaultAsset,
            String tone,
            VoiceDetail voice,
            @JsonProperty("primary_emotions") List<String> primaryEmotions,
            @JsonProperty("followup_ids") List<String> followupIds
    ) {
        public record VoiceDetail(
                @JsonProperty("voice_id") String voiceId,
                double speed,
                String pitch,
                @JsonProperty("reference_audio") String referenceAudio,
                @JsonProperty("has_reference_audio") boolean hasReferenceAudio
        ) {}

        public static RoleAdminDetail from(AgentPersonaProfile role) {
            String ref = role.voice().referenceAudio() == null ? "" : role.voice().referenceAudio();
            boolean hasRef = !ref.isBlank();
            return new RoleAdminDetail(
                    role.id(),
                    role.name(),
                    role.aliases(),
                    role.personaPrompt(),
                    role.temperature(),
                    role.ledColor(),
                    role.defaultAsset(),
                    role.tone(),
                    new VoiceDetail(role.voice().voiceId(), role.voice().speed(), role.voice().pitch(), ref, hasRef),
                    role.primaryEmotions(),
                    role.followupIds()
            );
        }
    }

    /**
     * 管理界面总览响应体（全部角色详情 + 全局配置 + 可选硬件动画白名单）。
     */
    public record RosterAdminOverview(
            @JsonProperty("max_speakers_per_turn") int maxSpeakersPerTurn,
            @JsonProperty("base_rules") String baseRules,
            @JsonProperty("allowed_assets") List<String> allowedAssets,
            List<RoleAdminDetail> roles
    ) {}
}

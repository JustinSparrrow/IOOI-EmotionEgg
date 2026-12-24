package com.iooi.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.entity.VoiceProfileEntity;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/**
 * 自定义声纹库 API 请求/响应 DTO。
 */
public final class VoiceProfileDtos {

    private VoiceProfileDtos() {}

    /**
     * 重命名或修改声纹备注请求体。
     */
    public record UpdateVoiceProfileRequest(
            @NotBlank(message = "声纹名称不能为空")
            @Size(max = 64, message = "声纹名称不能超过 64 字符")
            String name,

            @Size(max = 255, message = "备注不能超过 255 字符")
            String description
    ) {}

    /**
     * 从已有角色绑定的独立参考干声一键提取并存入声纹库的请求体。
     */
    public record CreateFromRoleRequest(
            @NotBlank(message = "声纹名称不能为空")
            @Size(max = 64, message = "声纹名称不能超过 64 字符")
            String name,

            @Size(max = 255, message = "备注不能超过 255 字符")
            String description
    ) {}

    /**
     * 声纹库条目对外展示结构。
     */
    public record VoiceProfileResponse(
            Long id,
            String name,
            String description,
            @JsonProperty("audio_path") String audioPath,
            @JsonProperty("voiceprint_file") String voiceprintFile,
            @JsonProperty("voiceprint_ready") boolean voiceprintReady,
            String status,
            @JsonProperty("created_at") OffsetDateTime createdAt,
            @JsonProperty("updated_at") OffsetDateTime updatedAt
    ) {
        public static VoiceProfileResponse from(VoiceProfileEntity entity) {
            String vpPath = entity.getVoiceprintPath();
            String vpFile = (vpPath == null || vpPath.isBlank())
                    ? ""
                    : java.nio.file.Path.of(vpPath).getFileName().toString();
            return new VoiceProfileResponse(
                    entity.getId(),
                    entity.getName(),
                    entity.getDescription(),
                    entity.getAudioPath(),
                    vpFile,
                    VoiceProfileEntity.STATUS_READY.equals(entity.getStatus()),
                    entity.getStatus(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt()
            );
        }
    }
}

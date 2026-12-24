package com.iooi.agent.controller;

import com.iooi.agent.council.AgentPersonaProfile;
import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.dto.VoiceProfileDtos.CreateFromRoleRequest;
import com.iooi.agent.dto.VoiceProfileDtos.UpdateVoiceProfileRequest;
import com.iooi.agent.dto.VoiceProfileDtos.VoiceProfileResponse;
import com.iooi.agent.service.VoiceProfileService;
import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import jakarta.validation.Valid;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 用户自定义声纹库（变声器音色管理）接口，均由用户 JWT {@code ROLE_USER} 保护。
 */
@RestController
@RequestMapping("/api/voice-profiles")
public class VoiceProfileController {

    private final VoiceProfileService voiceProfileService;
    private final AgentRosterLoader rosterLoader;

    public VoiceProfileController(VoiceProfileService voiceProfileService, AgentRosterLoader rosterLoader) {
        this.voiceProfileService = voiceProfileService;
        this.rosterLoader = rosterLoader;
    }

    /**
     * 列出当前用户的全部声纹条目（供管理页声纹库展示与 Agent 下拉自选）。
     */
    @GetMapping
    public List<VoiceProfileResponse> list(@AuthenticationPrincipal UserPrincipal principal) {
        return voiceProfileService.listByUser(requireUserId(principal));
    }

    /**
     * 上传或现场录制 5~15 秒干声并按用户自定义名称存入声纹库（返回 {@code 201 Created}）。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<VoiceProfileResponse> create(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam("name") String name,
            @RequestParam(name = "description", required = false, defaultValue = "") String description,
            @RequestParam("file") MultipartFile file
    ) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请上传或录制非空的参考干声");
        }
        try {
            VoiceProfileResponse created = voiceProfileService.create(
                    requireUserId(principal),
                    name,
                    description,
                    file.getOriginalFilename(),
                    file.getBytes()
            );
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } catch (IOException ex) {
            throw ApiException.badRequest("读取音频失败: " + ex.getMessage());
        }
    }

    /**
     * 将指定角色已上传/调试好的参考干声一键提取声纹向量并存入声纹库，同时将该角色绑定到新声纹条目。
     */
    @PostMapping("/from-role/{roleId}")
    public ResponseEntity<VoiceProfileResponse> createFromRole(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("roleId") String roleId,
            @Valid @RequestBody CreateFromRoleRequest req
    ) {
        AgentPersonaProfile role = rosterLoader.findById(roleId)
                .orElseThrow(() -> ApiException.notFound("角色不存在: " + roleId));
        Path sourceAudio = rosterLoader.resolveVoiceSamplePath(roleId)
                .orElseThrow(() -> ApiException.badRequest("该角色尚未绑定参考干声，无法提取声纹入库"));

        VoiceProfileResponse created = voiceProfileService.createFromExistingAudio(
                requireUserId(principal), req.name(), req.description(), sourceAudio
        );
        // 自动将该角色指向声纹库中的新条目，避免后续变成孤立样本
        VoiceProfile v = role.voice();
        AgentPersonaProfile rebound = new AgentPersonaProfile(
                role.id(), role.name(), role.aliases(), role.personaPrompt(), role.temperature(),
                role.ledColor(), role.defaultAsset(), role.tone(),
                new VoiceProfile(v.voiceId(), v.speed(), v.pitch(), created.audioPath()),
                role.primaryEmotions(), role.followupIds()
        );
        rosterLoader.upsertRole(rebound, false);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    /**
     * 对尚未提取特征的声纹记录重新触发预提取。
     */
    @PostMapping("/{id}/extract")
    public VoiceProfileResponse extract(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long profileId
    ) {
        return voiceProfileService.reextractVoiceprint(requireUserId(principal), profileId);
    }

    /**
     * 重命名声纹或修改备注。
     */
    @PutMapping("/{id}")
    public VoiceProfileResponse update(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long profileId,
            @Valid @RequestBody UpdateVoiceProfileRequest req
    ) {
        return voiceProfileService.update(requireUserId(principal), profileId, req);
    }

    /**
     * 删除声纹（返回 {@code 204 No Content}）。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long profileId
    ) {
        voiceProfileService.delete(requireUserId(principal), profileId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 试听声纹库里某条声纹的原始干声样本。
     */
    @GetMapping("/{id}/audio")
    public ResponseEntity<Resource> downloadAudio(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long profileId
    ) {
        Path path = voiceProfileService.resolveAudioPath(requireUserId(principal), profileId);
        try {
            byte[] bytes = Files.readAllBytes(path);
            String filename = path.getFileName().toString().toLowerCase();
            MediaType mediaType = filename.endsWith(".mp3")
                    ? MediaType.valueOf("audio/mpeg")
                    : filename.endsWith(".webm")
                            ? MediaType.valueOf("audio/webm")
                            : MediaType.valueOf("audio/wav");
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(new ByteArrayResource(bytes));
        } catch (IOException ex) {
            throw ApiException.notFound("读取声纹音频失败");
        }
    }

    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }
}

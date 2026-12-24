package com.iooi.agent.controller;

import com.iooi.agent.council.AgentPersonaProfile;
import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.dto.AgentRosterAdminDtos.RoleAdminDetail;
import com.iooi.agent.dto.AgentRosterAdminDtos.RosterAdminOverview;
import com.iooi.agent.dto.AgentRosterAdminDtos.RosterSettingsRequest;
import com.iooi.agent.dto.AgentRosterAdminDtos.UpsertRoleRequest;
import com.iooi.agent.llm.HardwareAssetWhitelist;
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
 * 可视化 Agent 角色管理后台接口（均由用户 JWT {@code ROLE_USER} 保护，支持热更新零重启生效）。
 *
 * <p>支持增删 Agent、修改命名/别名/Prompt/温度/灯色/动画/TTS音色、上传 5 秒音色克隆参考音频及一键恢复默认。
 */
@RestController
@RequestMapping("/api/agent/roster")
public class AgentRosterAdminController {

    private final AgentRosterLoader rosterLoader;

    public AgentRosterAdminController(AgentRosterLoader rosterLoader) {
        this.rosterLoader = rosterLoader;
    }

    /**
     * 获取完整管理总览（含各角色 Prompt、音色克隆状态、全局规则与硬件动画白名单）。
     */
    @GetMapping("/admin")
    public RosterAdminOverview getAdminOverview() {
        List<RoleAdminDetail> roles = rosterLoader.getAllRoles().stream()
                .map(RoleAdminDetail::from)
                .toList();
        return new RosterAdminOverview(
                rosterLoader.getMaxSpeakersPerTurn(),
                rosterLoader.getRawBaseRules(),
                HardwareAssetWhitelist.ORDERED_ASSETS,
                roles
        );
    }

    /**
     * 新增一个 Agent 角色（返回 {@code 201 Created}）。
     */
    @PostMapping("/roles")
    public ResponseEntity<RoleAdminDetail> createRole(@Valid @RequestBody UpsertRoleRequest req) {
        AgentPersonaProfile created = rosterLoader.upsertRole(req.toProfile(null), true);
        return ResponseEntity.status(HttpStatus.CREATED).body(RoleAdminDetail.from(created));
    }

    /**
     * 修改指定 Agent 角色的命名、Prompt、温度、音色或接力搭档（热生效）。
     */
    @PutMapping("/roles/{id}")
    public RoleAdminDetail updateRole(
            @PathVariable("id") String roleId,
            @Valid @RequestBody UpsertRoleRequest req
    ) {
        AgentPersonaProfile updated = rosterLoader.upsertRole(req.toProfile(roleId), false);
        return RoleAdminDetail.from(updated);
    }

    /**
     * 删除指定 Agent 角色（至少保留 1 个角色，返回 {@code 204 No Content}）。
     */
    @DeleteMapping("/roles/{id}")
    public ResponseEntity<Void> deleteRole(@PathVariable("id") String roleId) {
        rosterLoader.deleteRole(roleId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 为指定角色上传 5~15 秒参考干声样本，供本地 CosyVoice 2 / Fish-Speech 零样本音色克隆使用。
     */
    @PostMapping(value = "/roles/{id}/voice-sample", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public RoleAdminDetail uploadVoiceSample(
            @PathVariable("id") String roleId,
            @RequestParam("file") MultipartFile file
    ) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择要上传的音频文件");
        }
        try {
            AgentPersonaProfile updated = rosterLoader.saveVoiceSample(
                    roleId, file.getOriginalFilename(), file.getBytes()
            );
            return RoleAdminDetail.from(updated);
        } catch (IOException ex) {
            throw ApiException.badRequest("读取上传音频失败: " + ex.getMessage());
        }
    }

    /**
     * 试听指定角色已上传的参考干声样本。
     */
    @GetMapping("/roles/{id}/voice-sample")
    public ResponseEntity<Resource> downloadVoiceSample(@PathVariable("id") String roleId) {
        Path path = rosterLoader.resolveVoiceSamplePath(roleId)
                .orElseThrow(() -> ApiException.notFound("该角色尚未上传参考音频样本"));
        try {
            byte[] bytes = Files.readAllBytes(path);
            String filename = path.getFileName().toString();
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
            throw ApiException.notFound("读取参考音频失败");
        }
    }

    /**
     * 更新全局讨论设置（默认每轮接力人数、全体共享底线规则）。
     */
    @PutMapping("/settings")
    public RosterAdminOverview updateSettings(@Valid @RequestBody RosterSettingsRequest req) {
        rosterLoader.updateGlobalSettings(req.maxSpeakersPerTurn(), req.baseRules());
        return getAdminOverview();
    }

    /**
     * 一键恢复默认《头脑特工队》5 小人配置。
     */
    @PostMapping("/reset")
    public RosterAdminOverview resetToDefaults() {
        rosterLoader.resetToDefaults();
        return getAdminOverview();
    }
}

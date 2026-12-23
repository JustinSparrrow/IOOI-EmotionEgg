package com.iooi.agent.controller;

import com.iooi.agent.dto.CreateMemoryRequest;
import com.iooi.agent.dto.MemoryItemResponse;
import com.iooi.agent.dto.MemoryPreferenceRequest;
import com.iooi.agent.service.AgentMemoryService;
import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 长期记忆与隐私偏好控制接口（对应 docs/API.md §3.2，全部由用户 JWT {@code ROLE_USER} 保护）。
 */
@RestController
public class AgentMemoryController {

    private final AgentMemoryService memoryService;

    public AgentMemoryController(AgentMemoryService memoryService) {
        this.memoryService = memoryService;
    }

    /**
     * 查看当前用户所有未过期的长期记忆。
     */
    @GetMapping("/api/agent/memories")
    public List<MemoryItemResponse> listMemories(@AuthenticationPrincipal UserPrincipal principal) {
        return memoryService.listActiveMemories(requireUserId(principal));
    }

    /**
     * 手动写入一条长期记忆（返回 {@code 201 Created}）。
     */
    @PostMapping("/api/agent/memories")
    public ResponseEntity<MemoryItemResponse> createMemory(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody CreateMemoryRequest req
    ) {
        MemoryItemResponse created = memoryService.createMemory(requireUserId(principal), req);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    /**
     * 删除（遗忘）指定记忆（返回 {@code 204 No Content}，不存在或非本人返回 404）。
     */
    @DeleteMapping("/api/agent/memories/{id}")
    public ResponseEntity<Void> deleteMemory(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long memoryId
    ) {
        memoryService.deleteMemory(requireUserId(principal), memoryId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 开启/暂停自动记忆与对话记忆注入（返回 {@code 204 No Content}）。
     */
    @PutMapping("/api/agent/memory-preference")
    public ResponseEntity<Void> updatePreference(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody MemoryPreferenceRequest req
    ) {
        memoryService.updateMemoryPreference(requireUserId(principal), Boolean.TRUE.equals(req.paused()));
        return ResponseEntity.noContent().build();
    }

    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }
}

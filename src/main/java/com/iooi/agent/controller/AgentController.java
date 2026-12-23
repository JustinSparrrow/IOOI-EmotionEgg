package com.iooi.agent.controller;

import com.iooi.agent.dto.AgentTurnRequest;
import com.iooi.agent.dto.AgentTurnResponse;
import com.iooi.agent.service.AgentTurnService;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 智能体陪伴对话与运行审计接口（对应 docs/API.md §3.1）。
 *
 * <ul>
 *   <li>{@code POST /api/agent/turns}：仅允许树莓派硬件设备 {@code ROLE_DEVICE} 调用；</li>
 *   <li>{@code GET /api/agent/runs/{id}}：仅允许用户 JWT {@code ROLE_USER} 查看本人运行审计。</li>
 * </ul>
 */
@RestController
public class AgentController {

    private final AgentTurnService agentTurnService;

    public AgentController(AgentTurnService agentTurnService) {
        this.agentTurnService = agentTurnService;
    }

    /**
     * 硬件设备发起一轮实时陪伴对话（先幂等落库 → 抢占租约 → 无事务推理 → Fencing 回写）。
     */
    @PostMapping("/api/agent/turns")
    public AgentTurnResponse createTurn(
            @AuthenticationPrincipal DevicePrincipal principal,
            @Valid @RequestBody AgentTurnRequest req
    ) {
        DevicePrincipal device = requireDevice(principal);
        return agentTurnService.executeTurn(device.userId(), device.deviceId(), req);
    }

    /**
     * 用户端查看某次 Agent 运行审计与脱敏工具调用耗时（强绑定 userId 防越权）。
     */
    @GetMapping("/api/agent/runs/{id}")
    public AgentTurnResponse getRunAudit(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long runId
    ) {
        return agentTurnService.getRunAudit(requireUserId(principal), runId);
    }

    private DevicePrincipal requireDevice(DevicePrincipal principal) {
        if (principal == null || principal.deviceId() == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或设备凭证无效");
        }
        return principal;
    }

    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }
}

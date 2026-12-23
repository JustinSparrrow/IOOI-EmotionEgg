package com.iooi.agent.controller;

import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.council.DiscussionService;
import com.iooi.agent.dto.DiscussionStreamEvents.RosterRoleView;
import com.iooi.agent.dto.DiscussionStreamRequest;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.web.ApiException;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 《头脑特工队》多小人讨论流与角色花名册接口。
 *
 * <ul>
 *   <li>{@code GET /api/agent/roster}：公开返回当前已配置的角色花名册（前端与树莓派据此零硬编码渲染角色与音色）；</li>
 *   <li>{@code POST /api/agent/discussions/stream}：仅允许硬件设备 {@code ROLE_DEVICE} 调用，SSE 逐条推送小人发言并支持随时打断。</li>
 * </ul>
 */
@RestController
public class DiscussionController {

    private final AgentRosterLoader rosterLoader;
    private final DiscussionService discussionService;

    public DiscussionController(AgentRosterLoader rosterLoader, DiscussionService discussionService) {
        this.rosterLoader = rosterLoader;
        this.discussionService = discussionService;
    }

    /**
     * 获取当前已配置的多智能体花名册（支持二次开发更换 {@code roster.yml} 后前端自动同步）。
     */
    @GetMapping("/api/agent/roster")
    public List<RosterRoleView> getRoster() {
        return rosterLoader.getAllRoles().stream()
                .map(RosterRoleView::from)
                .toList();
    }

    /**
     * 发起可打断的多小人 SSE 接力讨论流（树莓派语音/网页剧场实时逐条接收小人发言与硬件演出指令）。
     */
    @PostMapping(value = "/api/agent/discussions/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamDiscussion(
            @AuthenticationPrincipal DevicePrincipal principal,
            @Valid @RequestBody DiscussionStreamRequest req
    ) {
        if (principal == null || principal.deviceId() == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或设备凭证无效");
        }
        return discussionService.startDiscussionStream(principal.userId(), principal.deviceId(), req);
    }
}

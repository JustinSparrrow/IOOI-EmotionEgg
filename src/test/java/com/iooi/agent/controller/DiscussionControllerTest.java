package com.iooi.agent.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.council.DiscussionService;
import com.iooi.agent.dto.DiscussionStreamRequest;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.GlobalExceptionHandler;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@link DiscussionController} WebMvc 安全切片测试：
 * 验证公开花名册接口与设备专属 SSE 讨论流的双认证隔离。
 */
@WebMvcTest(DiscussionController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class, AgentRosterLoader.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-discussion-controller-test-secret-32-bytes!",
        "app.jwt.expire-hours=72",
        "app.agents.data-dir=${java.io.tmpdir}/iooi-disc-test-agents"
})
class DiscussionControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "9".repeat(64);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @MockitoBean private DiscussionService discussionService;
    @MockitoBean private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void rosterEndpointIsPublicAndReturnsInsideOutRoles() throws Exception {
        mockMvc.perform(get("/api/agent/roster"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("joy"))
                .andExpect(jsonPath("$[0].name").value("乐乐"))
                .andExpect(jsonPath("$[0].voice.voice_id").value("zh-CN-XiaoxiaoNeural"))
                .andExpect(jsonPath("$.length()").value(5));
    }

    @Test
    void streamEndpointAcceptsDeviceTokenAndBlocksUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        SseEmitter emitter = new SseEmitter();
        emitter.complete();
        when(discussionService.startDiscussionStream(eq(42L), eq(7L), any(DiscussionStreamRequest.class)))
                .thenReturn(emitter);

        String payload = """
                {
                  "session_key": "sess-council",
                  "event_id": "disc-001",
                  "occurred_at": "2026-12-24T10:00:00+08:00",
                  "text": "明天答辩好紧张",
                  "emotion_label": "fear",
                  "max_speakers": 2
                }
                """;

        mockMvc.perform(post("/api/agent/discussions/stream")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(request().asyncStarted());

        // 用户 JWT 不能冒充设备发起 SSE 讨论流 -> 403
        mockMvc.perform(post("/api/agent/discussions/stream")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}

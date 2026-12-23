package com.iooi.agent.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.agent.dto.AgentTurnRequest;
import com.iooi.agent.dto.AgentTurnResponse;
import com.iooi.agent.dto.AgentTurnResponse.ToolCallItem;
import com.iooi.agent.service.AgentTurnService;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.ApiException;
import com.iooi.common.web.GlobalExceptionHandler;
import java.time.OffsetDateTime;
import java.util.List;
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

/**
 * {@link AgentController} WebMvc 安全切片测试：
 * 验证设备对话路由（ROLE_DEVICE）、用户审计路由（ROLE_USER）双向隔离与租约冲突 503 + Retry-After。
 */
@WebMvcTest(AgentController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-agent-controller-test-secret-key-32-bytes!",
        "app.jwt.expire-hours=72"
})
class AgentControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "d".repeat(64);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private AgentTurnService agentTurnService;

    @MockitoBean
    private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void createTurnAcceptsDeviceTokenAndBlocksUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        AgentTurnResponse mockResp = new AgentTurnResponse(
                12L, 3L, 101L, "completed", "", 2,
                "太棒了！考满分一定付出了很多努力吧～", "cheerful_egg", "warm", "anim_happy_jump",
                List.of(new ToolCallItem("query_recent_emotions", "ok", 18)),
                OffsetDateTime.parse("2026-12-24T09:30:02+08:00")
        );
        when(agentTurnService.executeTurn(eq(42L), eq(7L), any(AgentTurnRequest.class))).thenReturn(mockResp);

        String body = """
                {
                  "session_key": "sess-001",
                  "event_id": "turn-001",
                  "occurred_at": "2026-12-24T09:30:00+08:00",
                  "text": "今天数学测验考了满分！",
                  "emotion_label": "happy"
                }
                """;

        mockMvc.perform(post("/api/agent/turns")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run_id").value(12))
                .andExpect(jsonPath("$.status").value("completed"))
                .andExpect(jsonPath("$.asset_id").value("anim_happy_jump"))
                .andExpect(jsonPath("$.tools[0].name").value("query_recent_emotions"))
                .andExpect(jsonPath("$.tools[0].duration_ms").value(18));

        // 用户 JWT 不能冒充设备发起对话 -> 403
        mockMvc.perform(post("/api/agent/turns")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void createTurnReturns503WithRetryAfterWhenLeaseBusy() throws Exception {
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));
        when(agentTurnService.executeTurn(eq(42L), eq(7L), any(AgentTurnRequest.class)))
                .thenThrow(ApiException.serviceUnavailable("当前会话正在处理中，请稍后重试", 1));

        mockMvc.perform(post("/api/agent/turns")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "session_key": "sess-001",
                                  "event_id": "turn-busy",
                                  "occurred_at": "2026-12-24T09:30:00+08:00",
                                  "text": "连发两条",
                                  "emotion_label": "neutral"
                                }
                                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test
    void getRunAuditRequiresUserJwtAndBlocksDeviceToken() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));
        when(agentTurnService.getRunAudit(42L, 12L)).thenReturn(new AgentTurnResponse(
                12L, 3L, 101L, "completed", "", 1,
                "你好呀", "cheerful_egg", "warm", "anim_idle", List.of(),
                OffsetDateTime.parse("2026-12-24T09:30:02+08:00")
        ));

        mockMvc.perform(get("/api/agent/runs/12")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run_id").value(12))
                .andExpect(jsonPath("$.reply").value("你好呀"));

        mockMvc.perform(get("/api/agent/runs/12")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}

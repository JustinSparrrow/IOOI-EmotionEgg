package com.iooi.emotion.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.ApiException;
import com.iooi.common.web.GlobalExceptionHandler;
import com.iooi.emotion.dto.DominantEmotionResponse;
import com.iooi.emotion.dto.EmotionItemResponse;
import com.iooi.emotion.dto.EmotionPageResponse;
import com.iooi.emotion.dto.EmotionUploadRequest;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.service.EmotionService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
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
 * {@link EmotionController} 切片测试：验证设备上报、用户分页/趋势查询契约与双认证双向隔离。
 */
@WebMvcTest(EmotionController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-emotion-test-secret-key-at-least-32-bytes!",
        "app.jwt.expire-hours=72"
})
class EmotionControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "c".repeat(64);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private EmotionService emotionService;

    @MockitoBean
    private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void uploadAcceptsDeviceTokenAndRejectsUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));
        when(emotionService.upload(eq(42L), eq(7L), any(EmotionUploadRequest.class)))
                .thenReturn(new EmotionUploadResponse(101L, false));

        String payload = """
                {
                  "event_id": "evt-20261224-0001",
                  "occurred_at": "2026-12-24T09:30:00+08:00",
                  "text": "今天数学测验考了满分！",
                  "emotion_label": "happy",
                  "network_state": "wifi"
                }
                """;

        // 1. 合法设备 Token 上报成功
        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(101))
                .andExpect(jsonPath("$.duplicate").value(false));

        verify(emotionService).upload(eq(42L), eq(7L), any(EmotionUploadRequest.class));

        // 2. 用户 JWT 冒充设备上报 -> 403 FORBIDDEN
        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void uploadReturns409OnTamperConflictAnd413WhenBodyExceeds128Kb() throws Exception {
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));
        when(emotionService.upload(eq(42L), eq(7L), any(EmotionUploadRequest.class)))
                .thenThrow(ApiException.conflict("事件编号已用于不同内容"));

        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "event_id": "evt-dup",
                                  "occurred_at": "2026-12-24T09:30:00+08:00",
                                  "text": "篡改后的内容",
                                  "emotion_label": "sad"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("事件编号已用于不同内容"));

        // 超过 128 KB 的请求体直接返回 413
        String oversizedText = "a".repeat(132 * 1024);
        String hugeBody = """
                {
                  "event_id": "evt-huge",
                  "occurred_at": "2026-12-24T09:30:00+08:00",
                  "text": "%s",
                  "emotion_label": "happy"
                }
                """.formatted(oversizedText);
        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hugeBody))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"));
    }

    @Test
    void userQueriesReturnExpectedJsonAndBlockDeviceTokens() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        OffsetDateTime ts = OffsetDateTime.parse("2026-12-24T09:30:00+08:00");
        EmotionItemResponse item = new EmotionItemResponse(
                101L, 7L, "evt-1", ts, ts, "开心", "happy", "", "", "", "wifi", "", ""
        );
        when(emotionService.listEmotions(42L, "2026-12-24", 1, 20))
                .thenReturn(new EmotionPageResponse(List.of(item), 1, 20, 1));
        when(emotionService.getLastInteraction(42L)).thenReturn(item);
        when(emotionService.getEmotionYears(42L)).thenReturn(List.of(2026, 2025));
        when(emotionService.getDominantEmotions(42L, "year", 2026, null, null, null))
                .thenReturn(new DominantEmotionResponse(Map.of("2026-12", new DominantEmotionResponse.EmotionBucket("happy"))));

        // 1. 分页查询
        mockMvc.perform(get("/api/emotion/all")
                        .param("date", "2026-12-24")
                        .param("page", "1")
                        .param("page_size", "20")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.page_size").value(20))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].emotion_label").value("happy"));

        // 2. 最近一条情绪交互
        mockMvc.perform(get("/log/user/lastInteraction")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(101))
                .andExpect(jsonPath("$.event_id").value("evt-1"));

        // 3. 年份列表
        mockMvc.perform(get("/api/emotion-years")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0]").value(2026))
                .andExpect(jsonPath("$[1]").value(2025));

        // 4. 众数趋势
        mockMvc.perform(get("/api/emotions/dominant")
                        .param("filter", "year")
                        .param("year", "2026")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data['2026-12'].emotion_label").value("happy"));

        // 5. 设备 Token 尝试读取用户历史明细 -> 403 FORBIDDEN
        mockMvc.perform(get("/api/emotion/all")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}

package com.iooi.device.controller;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.ApiException;
import com.iooi.common.web.GlobalExceptionHandler;
import com.iooi.device.dto.BindDeviceRequest;
import com.iooi.device.dto.BindDeviceResponse;
import com.iooi.device.dto.DeviceStatusResponse;
import com.iooi.device.service.DeviceService;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@link DeviceController} 与双认证安全过滤器链（{@code ROLE_USER} vs {@code ROLE_DEVICE}）切片测试。
 */
@WebMvcTest(controllers = {DeviceController.class, DeviceControllerTest.DummyDeviceUploadController.class})
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        JwtService.class,
        DeviceControllerTest.DummyDeviceUploadController.class
})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-device-test-secret-key-at-least-32-bytes!",
        "app.jwt.expire-hours=72"
})
class DeviceControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "a".repeat(64);
    private static final String REVOKED_DEVICE_TOKEN = "egg_" + "b".repeat(64);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private DeviceService deviceService;

    @MockitoBean
    private DeviceTokenAuthenticator deviceTokenAuthenticator;

    /**
     * 测试专用占位接口，用于验证 SecurityConfig 中设备专属路由（/api/emotion/upload）的 ROLE_DEVICE 拦截与 Principal 注入。
     */
    @RestController
    static class DummyDeviceUploadController {
        @PostMapping("/api/emotion/upload")
        Map<String, Object> upload(@AuthenticationPrincipal DevicePrincipal principal) {
            return Map.of(
                    "device_id", principal.deviceId(),
                    "user_id", principal.userId()
            );
        }
    }

    @Test
    void bindDeviceReturns201WithNoStoreHeaderForUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceService.bindDevice(eq(42L), any(BindDeviceRequest.class)))
                .thenReturn(new BindDeviceResponse(1L, VALID_DEVICE_TOKEN));

        mockMvc.perform(post("/api/devices")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"卧室情绪蛋\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.device_id").value(1))
                .andExpect(jsonPath("$.device_token").value(VALID_DEVICE_TOKEN));

        verify(deviceService).bindDevice(42L, new BindDeviceRequest("卧室情绪蛋"));
    }

    @Test
    void bindDeviceReturns400WhenNameBlank() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");

        mockMvc.perform(post("/api/devices")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void revokeDeviceReturns204And404WhenNotOwned() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        doNothing().when(deviceService).revokeDevice(42L, 1L);
        doThrow(ApiException.notFound("设备不存在")).when(deviceService).revokeDevice(42L, 99L);

        mockMvc.perform(delete("/api/devices/1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/devices/99")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void getStatusReturns200ForUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceService.getDeviceStatus(42L, 1L))
                .thenReturn(new DeviceStatusResponse(false, false));

        mockMvc.perform(get("/api/devices/1/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(false))
                .andExpect(jsonPath("$.revoked").value(false));
    }

    @Test
    void dualAuthIsolatesUserRoutesAndDeviceRoutes() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));
        when(deviceTokenAuthenticator.authenticate(REVOKED_DEVICE_TOKEN))
                .thenReturn(Optional.empty());

        // 1. 合法设备 Token 可以访问设备专属路由，且准确注入 DevicePrincipal
        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.device_id").value(7))
                .andExpect(jsonPath("$.user_id").value(42));

        // 2. 已撤销的设备 Token 访问设备路由立刻返回 401
        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + REVOKED_DEVICE_TOKEN))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 3. 合法用户 JWT 尝试越权冒充设备调用设备路由 -> 返回 403 FORBIDDEN
        mockMvc.perform(post("/api/emotion/upload")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 4. 合法设备 Token 尝试越权调用用户端设备管理路由 -> 返回 403 FORBIDDEN
        mockMvc.perform(get("/api/devices/7/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}

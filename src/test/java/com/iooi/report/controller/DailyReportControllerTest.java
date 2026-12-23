package com.iooi.report.controller;

import static org.mockito.Mockito.doNothing;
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
import com.iooi.common.web.GlobalExceptionHandler;
import com.iooi.report.dto.DailyReportResponse;
import com.iooi.report.dto.DailyReportResponse.EmotionCountMap;
import com.iooi.report.service.DailyReportService;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@link DailyReportController} WebMvc 安全切片测试。
 */
@WebMvcTest(DailyReportController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-report-controller-test-secret-32-bytes!!",
        "app.jwt.expire-hours=72"
})
class DailyReportControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "f".repeat(64);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @MockitoBean private DailyReportService reportService;
    @MockitoBean private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void reportEndpointsWorkForUserJwtAndBlockDeviceToken() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        DailyReportResponse mockReport = new DailyReportResponse(
                LocalDate.of(2026, 12, 24),
                "ready",
                2L,
                2L,
                new EmotionCountMap(3, 1, 0, 1, 0, 0, 0),
                "2026-12-24 共记录 5 次情绪互动，整体以「开心」为主，继续照顾好自己的感受呀～",
                0,
                OffsetDateTime.parse("2026-12-24T21:00:00+08:00")
        );
        when(reportService.getReport(42L, "2026-12-24")).thenReturn(mockReport);
        doNothing().when(reportService).scheduleRetry(42L, "2026-12-24");

        mockMvc.perform(get("/api/reports/2026-12-24")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.report_date").value("2026-12-24"))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.counts.happy").value(3))
                .andExpect(jsonPath("$.completed_version").value(2));

        mockMvc.perform(post("/api/reports/2026-12-24/retry")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.message").value("Report retry scheduled"));
        verify(reportService).scheduleRetry(42L, "2026-12-24");

        // 设备 Token 不能访问用户日报接口 -> 403
        mockMvc.perform(get("/api/reports/2026-12-24")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}

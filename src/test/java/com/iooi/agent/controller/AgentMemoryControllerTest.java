package com.iooi.agent.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.agent.dto.CreateMemoryRequest;
import com.iooi.agent.dto.MemoryItemResponse;
import com.iooi.agent.dto.MemoryPreferenceResponse;
import com.iooi.agent.dto.MemoryReindexResponse;
import com.iooi.agent.dto.MemorySearchItemResponse;
import com.iooi.agent.service.AgentMemoryService;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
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
 * {@link AgentMemoryController} WebMvc 安全切片测试。
 */
@WebMvcTest(AgentMemoryController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-memory-controller-test-secret-32-bytes!!",
        "app.jwt.expire-hours=72"
})
class AgentMemoryControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "e".repeat(64);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @MockitoBean private AgentMemoryService memoryService;
    @MockitoBean private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void memoryEndpointsWorkForUserJwtAndRejectDeviceToken() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        MemoryItemResponse item = new MemoryItemResponse(
                5L, "preference", 101L, "喜欢打羽毛球", null, OffsetDateTime.parse("2026-12-24T10:00:00+08:00")
        );
        when(memoryService.listActiveMemories(42L)).thenReturn(List.of(item));
        when(memoryService.searchActiveMemories(42L, "羽毛球", 5)).thenReturn(List.of(
                new MemorySearchItemResponse(5L, "preference", "喜欢打羽毛球", 0.89, MemorySearchItemResponse.STRATEGY_VECTOR)
        ));
        when(memoryService.getMemoryPreference(42L)).thenReturn(
                new MemoryPreferenceResponse(false, "http:http://127.0.0.1:18090", 512, 3L, 3L)
        );
        when(memoryService.reindexMissingEmbeddings(42L)).thenReturn(
                new MemoryReindexResponse(2, 2, "http:http://127.0.0.1:18090")
        );
        when(memoryService.createMemory(eq(42L), any(CreateMemoryRequest.class))).thenReturn(item);
        doNothing().when(memoryService).deleteMemory(42L, 5L);
        doNothing().when(memoryService).updateMemoryPreference(42L, true);

        mockMvc.perform(get("/api/agent/memories")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(5))
                .andExpect(jsonPath("$[0].memory_type").value("preference"))
                .andExpect(jsonPath("$[0].content").value("喜欢打羽毛球"));

        mockMvc.perform(get("/api/agent/memories/search")
                        .param("q", "羽毛球")
                        .param("topK", "5")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(5))
                .andExpect(jsonPath("$[0].similarity").value(0.89))
                .andExpect(jsonPath("$[0].strategy").value("vector"));

        mockMvc.perform(get("/api/agent/memory-preference")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paused").value(false))
                .andExpect(jsonPath("$.embedding_dimension").value(512))
                .andExpect(jsonPath("$.embedded_count").value(3));

        mockMvc.perform(post("/api/agent/memories/reindex")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(2));

        mockMvc.perform(post("/api/agent/memories")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"interaction_id\":101,\"content\":\"喜欢打羽毛球\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(5));

        mockMvc.perform(delete("/api/agent/memories/5")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(put("/api/agent/memory-preference")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paused\":true}"))
                .andExpect(status().isNoContent());
        verify(memoryService).updateMemoryPreference(42L, true);

        // 设备 Token 不能越权管理用户长期记忆 -> 403
        mockMvc.perform(get("/api/agent/memories")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}

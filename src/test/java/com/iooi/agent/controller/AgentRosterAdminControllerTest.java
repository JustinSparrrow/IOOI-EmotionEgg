package com.iooi.agent.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.GlobalExceptionHandler;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@link AgentRosterAdminController} 热更新 CRUD + 5 秒音色样本上传 + 双认证安全测试。
 */
@WebMvcTest(AgentRosterAdminController.class)
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        JwtService.class,
        AgentRosterAdminControllerTest.TempRosterConfig.class
})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-roster-admin-test-secret-key-32-bytes!!",
        "app.jwt.expire-hours=72"
})
class AgentRosterAdminControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "a".repeat(64);

    @TempDir
    static Path tempDir;

    @TestConfiguration
    static class TempRosterConfig {
        @Bean
        AgentRosterLoader agentRosterLoader() {
            return new AgentRosterLoader(tempDir.resolve("agents").toString());
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private AgentRosterLoader rosterLoader;
    @MockitoBean private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void fullCrudVoiceSampleUploadAndRbacIsolationWorkEndToEnd() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        // 1. 设备 Token 不允许访问管理后台 -> 403
        mockMvc.perform(get("/api/agent/roster/admin")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(status().isForbidden());

        // 2. 用户 JWT 查看管理总览（默认 5 个头脑特工队小人）
        mockMvc.perform(get("/api/agent/roster/admin")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles.length()").value(5));

        // 3. 新增自定义 Agent（牛顿）
        String newRoleJson = """
                {
                  "id": "newton",
                  "name": "牛顿",
                  "aliases": ["牛顿", "老牛"],
                  "persona_prompt": "角色：牛顿，严谨理性，喜欢追问底层原理。",
                  "temperature": 0.4,
                  "led_color": "#38BDF8",
                  "default_asset": "anim_curious_tilt",
                  "tone": "analytical",
                  "voice": {"voice_id": "zh-CN-YunyangNeural", "speed": 1.0, "pitch": "0st"},
                  "primary_emotions": ["neutral"],
                  "followup_ids": ["joy"]
                }
                """;
        mockMvc.perform(post("/api/agent/roster/roles")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(newRoleJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("newton"))
                .andExpect(jsonPath("$.name").value("牛顿"));

        // 4. 上传 5 秒参考干声样本并验证热绑定成功
        MockMultipartFile sample = new MockMultipartFile(
                "file", "newton_5s.wav", "audio/wav", "RIFF-fake-wav-data".getBytes()
        );
        mockMvc.perform(multipart("/api/agent/roster/roles/newton/voice-sample")
                        .file(sample)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.voice.has_reference_audio").value(true));

        // 5. 更新角色名称并保留已上传参考音频
        String updatedJson = newRoleJson.replace("牛顿", "爱因斯坦");
        mockMvc.perform(put("/api/agent/roster/roles/newton")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updatedJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("爱因斯坦"))
                .andExpect(jsonPath("$.voice.has_reference_audio").value(true));

        // 6. 删除新建角色 -> 204，恢复 5 人
        mockMvc.perform(delete("/api/agent/roster/roles/newton")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isNoContent());
        assertThat(rosterLoader.getAllRoles()).hasSize(5);
    }
}

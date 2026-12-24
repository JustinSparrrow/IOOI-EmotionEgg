package com.iooi.agent.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.dto.VoiceProfileDtos.VoiceProfileResponse;
import com.iooi.agent.service.VoiceProfileService;
import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.GlobalExceptionHandler;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 自定义声纹库接口 Web 切片测试：校验 ROLE_USER 鉴权、列表查询、干声入库与删除。
 */
@WebMvcTest(VoiceProfileController.class)
@Import({SecurityConfig.class, JwtService.class, GlobalExceptionHandler.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-voice-profile-test-secret-32-bytes!!",
        "app.jwt.expire-hours=72"
})
class VoiceProfileControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private VoiceProfileService voiceProfileService;

    @MockitoBean
    private AgentRosterLoader agentRosterLoader;

    @Test
    void enforcesUserAuthAndHandlesVoiceProfileCrud() throws Exception {
        // 1. 未认证返回 401
        mockMvc.perform(get("/api/voice-profiles"))
                .andExpect(status().isUnauthorized());

        String userJwt = jwtService.issueUserToken(7L, "alice");
        OffsetDateTime now = OffsetDateTime.now();
        VoiceProfileResponse sample = new VoiceProfileResponse(
                1L, "我的原声", "本人声音", "data/voice_library/user_7/vp_1.webm",
                "vp_1.webm.spk.pt", true, "ready", now, now
        );

        // 2. 列表查询
        when(voiceProfileService.listByUser(7L)).thenReturn(List.of(sample));
        mockMvc.perform(get("/api/voice-profiles").header("Authorization", "Bearer " + userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("我的原声"))
                .andExpect(jsonPath("$[0].voiceprint_ready").value(true));

        // 3. 上传干声入库 -> 201 Created
        when(voiceProfileService.create(eq(7L), eq("我的原声"), eq(""), eq("clip.webm"), any()))
                .thenReturn(sample);
        MockMultipartFile file = new MockMultipartFile("file", "clip.webm", "audio/webm", new byte[] {1, 2, 3, 4});
        mockMvc.perform(multipart("/api/voice-profiles")
                        .file(file)
                        .param("name", "我的原声")
                        .header("Authorization", "Bearer " + userJwt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("我的原声"));

        // 4. 删除 -> 204 No Content
        mockMvc.perform(delete("/api/voice-profiles/1").header("Authorization", "Bearer " + userJwt))
                .andExpect(status().isNoContent());
    }
}

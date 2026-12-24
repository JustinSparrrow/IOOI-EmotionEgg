package com.iooi.agent.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.council.DiscussionService;
import com.iooi.agent.speech.SpeechGateway;
import com.iooi.agent.speech.SpeechGateway.SynthesizedAudio;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@link VoiceController} WebMvc 安全切片测试：验证音频流式对话（ROLE_DEVICE）与 TTS 试听（USER/DEVICE）。
 */
@WebMvcTest(VoiceController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class, AgentRosterLoader.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-voice-controller-test-secret-32-bytes!!",
        "app.jwt.expire-hours=72",
        "app.agents.data-dir=${java.io.tmpdir}/iooi-voice-test-agents"
})
class VoiceControllerTest {

    private static final String VALID_DEVICE_TOKEN = "egg_" + "b".repeat(64);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @MockitoBean private DiscussionService discussionService;
    @MockitoBean private SpeechGateway speechGateway;
    @MockitoBean private DeviceTokenAuthenticator deviceTokenAuthenticator;

    @Test
    void ttsPreviewReturnsAudioBytesForUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        byte[] fakeMp3 = "ID3-fake-mp3-bytes".getBytes();
        when(speechGateway.synthesize(eq("你好呀"), any(), eq("neutral"), eq("energetic")))
                .thenReturn(Optional.of(new SynthesizedAudio(fakeMp3, "audio/mpeg", "edge-tts:zh-CN-XiaoxiaoNeural")));

        mockMvc.perform(post("/api/agent/tts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"你好呀\",\"role_id\":\"joy\"}"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("audio/mpeg"))
                .andExpect(header().string("X-Speech-Engine", "edge-tts:zh-CN-XiaoxiaoNeural"))
                .andExpect(content().bytes(fakeMp3));
    }

    @Test
    void voiceStreamRequiresDeviceTokenAndBlocksUserJwt() throws Exception {
        String userJwt = jwtService.issueUserToken(42L, "alice");
        when(deviceTokenAuthenticator.authenticate(VALID_DEVICE_TOKEN))
                .thenReturn(Optional.of(new DevicePrincipal(7L, 42L, "树莓派情绪蛋")));

        SseEmitter emitter = new SseEmitter();
        emitter.complete();
        when(discussionService.startVoiceDiscussionStream(
                eq(42L), eq(7L), any(), any(), any(), eq("sess-v1"), any(), any(), any()
        )).thenReturn(emitter);

        MockMultipartFile audio = new MockMultipartFile("file", "hi.wav", "audio/wav", "RIFF-audio".getBytes());

        mockMvc.perform(multipart("/api/agent/voice/stream")
                        .file(audio)
                        .param("session_key", "sess-v1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_DEVICE_TOKEN))
                .andExpect(request().asyncStarted());

        // 用户 JWT 不能调设备语音流 -> 403
        mockMvc.perform(multipart("/api/agent/voice/stream")
                        .file(audio)
                        .param("session_key", "sess-v1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt))
                .andExpect(status().isForbidden());
    }
}

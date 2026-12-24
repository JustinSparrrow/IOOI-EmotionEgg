package com.iooi.agent.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.council.AgentPersonaProfile;
import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.agent.council.AgentRosterLoader;
import com.iooi.agent.council.DiscussionService;
import com.iooi.agent.speech.SpeechGateway;
import com.iooi.agent.speech.SpeechGateway.SynthesizedAudio;
import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 语音交互接口（音频上传流式对话 + 单句多音色 TTS 试听合成）。
 */
@RestController
public class VoiceController {

    private static final long MAX_AUDIO_UPLOAD_BYTES = 10L * 1024L * 1024L;

    private final DiscussionService discussionService;
    private final AgentRosterLoader rosterLoader;
    private final SpeechGateway speechGateway;

    public VoiceController(
            DiscussionService discussionService,
            AgentRosterLoader rosterLoader,
            SpeechGateway speechGateway
    ) {
        this.discussionService = discussionService;
        this.rosterLoader = rosterLoader;
        this.speechGateway = speechGateway;
    }

    /**
     * 树莓派 / 网页麦克风上传短音频，执行「ASR+声学情绪 → 多小人接力讨论 → 逐条语音合成」全链路 SSE 流。
     */
    @PostMapping(
            value = "/api/agent/voice/stream",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE
    )
    public SseEmitter streamVoiceDiscussion(
            @AuthenticationPrincipal DevicePrincipal principal,
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "session_key", defaultValue = "sess-voice-default") String sessionKey,
            @RequestParam(name = "preferred_speaker", required = false) String preferredSpeaker,
            @RequestParam(name = "max_speakers", required = false) Integer maxSpeakers,
            @RequestParam(name = "interrupted_epoch", required = false) Long interruptedEpoch
    ) {
        if (principal == null || principal.deviceId() == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或设备凭证无效");
        }
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请上传非空的语音音频文件");
        }
        if (file.getSize() > MAX_AUDIO_UPLOAD_BYTES) {
            throw ApiException.payloadTooLarge("语音文件大小不能超过 10 MB");
        }
        try {
            return discussionService.startVoiceDiscussionStream(
                    principal.userId(),
                    principal.deviceId(),
                    file.getBytes(),
                    file.getOriginalFilename(),
                    file.getContentType(),
                    sessionKey,
                    preferredSpeaker,
                    maxSpeakers,
                    interruptedEpoch
            );
        } catch (IOException ex) {
            throw ApiException.badRequest("读取上传语音失败: " + ex.getMessage());
        }
    }

    /**
     * 单句 TTS 试听合成接口（供 Agent 管理界面试听小人音色、或前端按需补播语音）。
     */
    @PostMapping("/api/agent/tts")
    public ResponseEntity<byte[]> synthesizePreview(@Valid @RequestBody TtsPreviewRequest req) {
        VoiceProfile voice;
        String tone = req.tone() == null ? "warm" : req.tone();
        if (req.roleId() != null && !req.roleId().isBlank()) {
            AgentPersonaProfile role = rosterLoader.findById(req.roleId())
                    .orElseThrow(() -> ApiException.notFound("角色不存在: " + req.roleId()));
            // 允许管理页试听时临时覆盖下拉框选中的声纹路径、语速或音色，无需先保存也能即选即听
            String effectiveRef = req.referenceAudio() != null ? req.referenceAudio() : role.voice().referenceAudio();
            String effectiveVoiceId = (req.voiceId() != null && !req.voiceId().isBlank()) ? req.voiceId() : role.voice().voiceId();
            double effectiveSpeed = req.speed() != null ? req.speed() : role.voice().speed();
            String effectivePitch = (req.pitch() != null && !req.pitch().isBlank()) ? req.pitch() : role.voice().pitch();
            voice = new VoiceProfile(effectiveVoiceId, effectiveSpeed, effectivePitch, effectiveRef);
            if (req.tone() == null || req.tone().isBlank()) {
                tone = role.tone();
            }
        } else {
            voice = new VoiceProfile(
                    req.voiceId() == null ? "zh-CN-XiaoxiaoNeural" : req.voiceId(),
                    req.speed() == null ? 1.0 : req.speed(),
                    req.pitch() == null ? "0st" : req.pitch(),
                    req.referenceAudio() == null ? "" : req.referenceAudio()
            );
        }

        SynthesizedAudio audio = speechGateway.synthesize(
                req.text(), voice, req.emotion() == null ? "neutral" : req.emotion(), tone
        ).orElseThrow(() -> ApiException.serviceUnavailable(
                "TTS 语音服务未启动或暂不可用（请先启动 scripts/voice_service/server.py）", 2
        ));

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(audio.contentType()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Speech-Engine", audio.engine())
                .body(audio.audioBytes());
    }

    public record TtsPreviewRequest(
            @NotBlank(message = "合成文本 text 不能为空")
            @Size(max = 300, message = "单次试听文本不能超过 300 字符")
            String text,

            @JsonProperty("role_id") String roleId,
            @JsonProperty("voice_id") String voiceId,
            Double speed,
            String pitch,
            String emotion,
            String tone,
            @JsonProperty("reference_audio") String referenceAudio
    ) {}
}

package com.iooi.agent.speech;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.service.EmotionLabelNormalizer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * 基于 HTTP RestClient 对接本地 Python 语音微服务（{@code scripts/voice_service/server.py}）的实现。
 */
public class HttpSpeechServiceGateway implements SpeechGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpSpeechServiceGateway.class);

    private final RestClient restClient;
    private final String baseUrl;

    public HttpSpeechServiceGateway(SpeechProperties properties) {
        this.baseUrl = properties.baseUrl().replaceAll("/+$", "");
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(properties.timeoutSeconds()));
        this.restClient = RestClient.builder()
                .baseUrl(this.baseUrl)
                .requestFactory(factory)
                .build();
    }

    @Override
    public TranscriptionResult transcribeAndDetectEmotion(byte[] audioBytes, String filename, String contentType) {
        if (audioBytes == null || audioBytes.length == 0) {
            throw ApiException.badRequest("上传的语音音频不能为空");
        }
        String safeName = (filename == null || filename.isBlank()) ? "input.wav" : filename;
        ByteArrayResource resource = new ByteArrayResource(audioBytes) {
            @Override
            public String getFilename() {
                return safeName;
            }
        };
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", resource);

        String traceId = "sp-" + UUID.randomUUID().toString().substring(0, 8);
        long startNs = System.nanoTime();
        log.info("[trace={}] ASR request -> file={} bytes={}", traceId, safeName, audioBytes.length);

        try {
            AsrApiResponse resp = restClient.post()
                    .uri("/asr")
                    .header("X-Trace-Id", traceId)
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(body)
                    .retrieve()
                    .body(AsrApiResponse.class);

            if (resp == null || resp.text() == null || resp.text().isBlank()) {
                throw ApiException.badRequest("未识别到有效语音内容，请靠近麦克风重试");
            }
            String normalizedEmotion = safeNormalizeEmotion(resp.emotionLabel());
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("[trace={}] ASR ok <- emotion={} textLen={} cost={}ms",
                    traceId, normalizedEmotion, resp.text().trim().length(), costMs);
            return new TranscriptionResult(
                    resp.text().trim(),
                    normalizedEmotion,
                    resp.confidence() == null ? 0.8 : resp.confidence(),
                    resp.engine() == null ? "python-asr" : resp.engine()
            );
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("[trace={}] Speech ASR failed (service={}, cost={}ms): {}", traceId, baseUrl, costMs, ex.getMessage());
            throw ApiException.serviceUnavailable("语音识别服务未启动或暂不可用（请先启动 scripts/voice_service）", 2);
        }
    }

    @Override
    public Optional<SynthesizedAudio> synthesize(String text, VoiceProfile voice, String emotionLabel, String tone) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String traceId = "sp-" + UUID.randomUUID().toString().substring(0, 8);
        String voiceId = voice == null ? "zh-CN-XiaoxiaoNeural" : voice.voiceId();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text.trim());
        payload.put("voice_id", voiceId);
        payload.put("speed", voice == null ? 1.0 : voice.speed());
        payload.put("pitch", voice == null ? "0st" : voice.pitch());
        payload.put("reference_audio_path", voice == null ? "" : voice.referenceAudio());
        payload.put("emotion", emotionLabel == null ? "neutral" : emotionLabel);
        payload.put("tone", tone == null ? "warm" : tone);

        long startNs = System.nanoTime();
        log.info("[trace={}] TTS request -> voice={} emotion={} textLen={}",
                traceId, voiceId, emotionLabel, text.trim().length());

        try {
            ResponseEntity<byte[]> entity = restClient.post()
                    .uri("/tts")
                    .header("X-Trace-Id", traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .toEntity(byte[].class);

            byte[] audio = entity.getBody();
            if (audio == null || audio.length == 0) {
                log.warn("[trace={}] TTS returned empty body", traceId);
                return Optional.empty();
            }
            MediaType ct = entity.getHeaders().getContentType();
            String mime = ct == null ? "audio/mpeg" : ct.toString();
            String engine = entity.getHeaders().getFirst("X-Speech-Engine");
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("[trace={}] TTS ok <- engine={} bytes={} cost={}ms",
                    traceId, engine == null ? "python-tts" : engine, audio.length, costMs);
            return Optional.of(new SynthesizedAudio(audio, mime, engine == null ? "python-tts" : engine));
        } catch (Exception ex) {
            // TTS 合成失败不影响文字与动画主链路，温和降级
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("[trace={}] Speech TTS degraded (service={}, voice={}, cost={}ms): {}",
                    traceId, baseUrl, voiceId, costMs, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<String> extractVoiceprint(String referenceAudioPath) {
        if (referenceAudioPath == null || referenceAudioPath.isBlank()) {
            return Optional.empty();
        }
        String traceId = "sp-" + UUID.randomUUID().toString().substring(0, 8);
        long startNs = System.nanoTime();
        log.info("[trace={}] Voiceprint extract -> path={}", traceId, referenceAudioPath);
        try {
            VoiceprintExtractApiResponse resp = restClient.post()
                    .uri("/voiceprint/extract")
                    .header("X-Trace-Id", traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("reference_audio_path", referenceAudioPath))
                    .retrieve()
                    .body(VoiceprintExtractApiResponse.class);
            if (resp == null || resp.voiceprintPath() == null || resp.voiceprintPath().isBlank()) {
                return Optional.empty();
            }
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("[trace={}] Voiceprint extract ok <- status={} cost={}ms", traceId, resp.cacheStatus(), costMs);
            return Optional.of(resp.voiceprintPath().trim());
        } catch (Exception ex) {
            long costMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("[trace={}] Voiceprint extract skipped (cost={}ms): {}", traceId, costMs, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public String providerName() {
        return "http:" + baseUrl;
    }

    private String safeNormalizeEmotion(String raw) {
        if (raw == null || raw.isBlank()) {
            return "neutral";
        }
        try {
            return EmotionLabelNormalizer.normalize(raw);
        } catch (ApiException ex) {
            return "neutral";
        }
    }

    private record AsrApiResponse(
            String text,
            @JsonProperty("emotion_label") String emotionLabel,
            Double confidence,
            String engine
    ) {}

    private record VoiceprintExtractApiResponse(
            @JsonProperty("voiceprint_path") String voiceprintPath,
            @JsonProperty("cache_status") String cacheStatus
    ) {}
}

package com.iooi.agent.service;

import com.iooi.agent.dto.VoiceProfileDtos.UpdateVoiceProfileRequest;
import com.iooi.agent.dto.VoiceProfileDtos.VoiceProfileResponse;
import com.iooi.agent.entity.VoiceProfileEntity;
import com.iooi.agent.repository.VoiceProfileRepository;
import com.iooi.agent.speech.SpeechGateway;
import com.iooi.common.web.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户自定义声纹库核心业务服务。
 *
 * <p>职责：
 * <ul>
 *   <li>将用户录制的 5~15 秒干声独立保存到 {@code data/voice_library/{userId}/} 并在 PostgreSQL 落库命名；</li>
 *   <li>入库后自动尝试调用本地 Python 语音微服务预提取 {@code .spk.pt} 声纹向量（若服务未启动则温和降级为 {@code pending}）；</li>
 *   <li>支持重命名、试听、删除与任意 Agent 下拉复用，彻底解耦“声纹”与“Agent 名称”。</li>
 * </ul>
 */
@Service
public class VoiceProfileService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> ALLOWED_AUDIO_EXTS = Set.of("wav", "mp3", "webm", "ogg", "m4a", "flac");
    private static final long MAX_AUDIO_BYTES = 10L * 1024L * 1024L;

    private final VoiceProfileRepository voiceProfileRepository;
    private final SpeechGateway speechGateway;
    private final Path libraryRoot;

    @Autowired
    public VoiceProfileService(
            VoiceProfileRepository voiceProfileRepository,
            SpeechGateway speechGateway,
            @Value("${app.agents.voice-library-dir:data/voice_library}") String libraryDir
    ) {
        this(voiceProfileRepository, speechGateway, Path.of(libraryDir));
    }

    public VoiceProfileService(
            VoiceProfileRepository voiceProfileRepository,
            SpeechGateway speechGateway,
            Path libraryRoot
    ) {
        this.voiceProfileRepository = voiceProfileRepository;
        this.speechGateway = speechGateway;
        this.libraryRoot = libraryRoot;
    }

    /**
     * 查询当前用户的全部自定义声纹列表（按创建时间倒序）。
     */
    @Transactional(readOnly = true)
    public List<VoiceProfileResponse> listByUser(Long userId) {
        return voiceProfileRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId).stream()
                .map(VoiceProfileResponse::from)
                .toList();
    }

    /**
     * 新建自定义声纹：保存干声文件 -> 落库记录 -> 尝试预提取 CosyVoice 2 声纹向量（`.spk.pt`）。
     */
    public VoiceProfileResponse create(
            Long userId,
            String rawName,
            String rawDescription,
            String originalFilename,
            byte[] audioBytes
    ) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || name.length() > 64) {
            throw ApiException.badRequest("声纹名称不能为空且不能超过 64 字符");
        }
        String description = rawDescription == null ? "" : rawDescription.trim();
        if (description.length() > 255) {
            throw ApiException.badRequest("声纹备注不能超过 255 字符");
        }
        if (audioBytes == null || audioBytes.length == 0) {
            throw ApiException.badRequest("上传的声纹干声不能为空");
        }
        if (audioBytes.length > MAX_AUDIO_BYTES) {
            throw ApiException.payloadTooLarge("声纹干声大小不能超过 10 MB");
        }
        if (voiceProfileRepository.existsByUserIdAndName(userId, name)) {
            throw ApiException.conflict("声纹名称已存在，请换一个名字：" + name);
        }

        // 1. 落盘保存原始 5~15 秒参考干声
        String ext = extractSafeAudioExt(originalFilename);
        String storedAudioPath = persistAudioBytes(userId, ext, audioBytes);

        // 2. 在数据库事务外尝试预提取声纹向量（避免耗时推理占着数据库连接池！）
        Optional<String> extractedVoiceprint = speechGateway.extractVoiceprint(storedAudioPath);

        // 3. 写入 PostgreSQL voice_profiles 表
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        VoiceProfileEntity entity = VoiceProfileEntity.create(userId, name, description, storedAudioPath, now);
        extractedVoiceprint.ifPresent(vpPath -> entity.markVoiceprintReady(vpPath, now));
        VoiceProfileEntity saved = voiceProfileRepository.save(entity);
        return VoiceProfileResponse.from(saved);
    }

    /**
     * 从磁盘已有音频文件（如某角色此前独立上传的干声）拷贝入声纹库并立刻预提取 `.spk.pt` 声纹向量。
     */
    public VoiceProfileResponse createFromExistingAudio(
            Long userId,
            String rawName,
            String rawDescription,
            Path sourceAudioPath
    ) {
        if (sourceAudioPath == null || !Files.isRegularFile(sourceAudioPath)) {
            throw ApiException.notFound("源参考音频不存在，请先上传或录制 5 秒干声");
        }
        try {
            byte[] bytes = Files.readAllBytes(sourceAudioPath);
            return create(userId, rawName, rawDescription, sourceAudioPath.getFileName().toString(), bytes);
        } catch (IOException ex) {
            throw ApiException.badRequest("读取源参考音频失败: " + ex.getMessage());
        }
    }

    /**
     * 对暂未提取声纹向量（pending）的记录手动重新触发预提取。
     */
    public VoiceProfileResponse reextractVoiceprint(Long userId, Long profileId) {
        VoiceProfileEntity entity = voiceProfileRepository.findByIdAndUserId(profileId, userId)
                .orElseThrow(() -> ApiException.notFound("声纹记录不存在"));
        Optional<String> vpPath = speechGateway.extractVoiceprint(entity.getAudioPath());
        if (vpPath.isEmpty()) {
            throw ApiException.serviceUnavailable("本地语音微服务未就绪，暂时无法提取声纹特征", 2);
        }
        entity.markVoiceprintReady(vpPath.get(), OffsetDateTime.now(SHANGHAI));
        return VoiceProfileResponse.from(voiceProfileRepository.save(entity));
    }

    /**
     * 修改声纹自定义名称或备注。
     */
    @Transactional
    public VoiceProfileResponse update(Long userId, Long profileId, UpdateVoiceProfileRequest req) {
        VoiceProfileEntity entity = voiceProfileRepository.findByIdAndUserId(profileId, userId)
                .orElseThrow(() -> ApiException.notFound("声纹记录不存在"));
        String nextName = req.name().trim();
        if (voiceProfileRepository.existsByUserIdAndNameAndIdNot(userId, nextName, profileId)) {
            throw ApiException.conflict("声纹名称已存在：" + nextName);
        }
        entity.rename(nextName, req.description() == null ? null : req.description().trim(), OffsetDateTime.now(SHANGHAI));
        return VoiceProfileResponse.from(voiceProfileRepository.save(entity));
    }

    /**
     * 删除指定声纹记录，并顺手清理本地干声与 `.spk.pt` 缓存文件。
     */
    @Transactional
    public void delete(Long userId, Long profileId) {
        VoiceProfileEntity entity = voiceProfileRepository.findByIdAndUserId(profileId, userId)
                .orElseThrow(() -> ApiException.notFound("声纹记录不存在"));
        String audioPath = entity.getAudioPath();
        String vpPath = entity.getVoiceprintPath();
        voiceProfileRepository.delete(entity);

        deleteFileQuietly(audioPath);
        deleteFileQuietly(vpPath);
        if (audioPath != null && !audioPath.isBlank()) {
            deleteFileQuietly(audioPath + ".spk.pt");
        }
    }

    /**
     * 解析声纹原始音频路径（供管理页试听干声）。
     */
    @Transactional(readOnly = true)
    public Path resolveAudioPath(Long userId, Long profileId) {
        VoiceProfileEntity entity = voiceProfileRepository.findByIdAndUserId(profileId, userId)
                .orElseThrow(() -> ApiException.notFound("声纹记录不存在"));
        Path path = Path.of(entity.getAudioPath());
        if (!Files.isRegularFile(path)) {
            throw ApiException.notFound("声纹原始音频文件不存在");
        }
        return path;
    }

    private String persistAudioBytes(Long userId, String ext, byte[] audioBytes) {
        try {
            Path userDir = libraryRoot.resolve("user_" + userId);
            Files.createDirectories(userDir);
            String filename = "vp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "." + ext;
            Path target = userDir.resolve(filename);
            Files.write(target, audioBytes);
            return target.toAbsolutePath().normalize().toString();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to persist voice profile audio", ex);
        }
    }

    private String extractSafeAudioExt(String filename) {
        if (filename != null && filename.contains(".")) {
            String ext = filename.substring(filename.lastIndexOf('.') + 1).trim().toLowerCase(Locale.ROOT);
            if (ALLOWED_AUDIO_EXTS.contains(ext)) {
                return ext;
            }
        }
        return "wav";
    }

    private void deleteFileQuietly(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(Path.of(rawPath));
        } catch (IOException ignored) {
            // 文件清理失败不影响数据库删除主流程
        }
    }
}

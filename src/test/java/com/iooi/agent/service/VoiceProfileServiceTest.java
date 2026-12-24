package com.iooi.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.agent.dto.VoiceProfileDtos.UpdateVoiceProfileRequest;
import com.iooi.agent.dto.VoiceProfileDtos.VoiceProfileResponse;
import com.iooi.agent.entity.VoiceProfileEntity;
import com.iooi.agent.repository.VoiceProfileRepository;
import com.iooi.agent.speech.SpeechGateway;
import com.iooi.common.web.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 自定义声纹库核心业务单元测试：验证干声落盘、声纹预提取状态机、重名校验与级联文件清理。
 */
class VoiceProfileServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void createsPersistsExtractsAndDeletesVoiceProfile() throws Exception {
        VoiceProfileRepository repo = mock(VoiceProfileRepository.class);
        SpeechGateway speechGateway = mock(SpeechGateway.class);
        VoiceProfileService service = new VoiceProfileService(repo, speechGateway, tempDir);

        when(repo.existsByUserIdAndName(1L, "我的原声")).thenReturn(false);
        when(speechGateway.extractVoiceprint(anyString())).thenAnswer(inv -> {
            String audioPath = inv.getArgument(0);
            Path spk = Path.of(audioPath + ".spk.pt");
            Files.write(spk, new byte[] {1, 2, 3});
            return Optional.of(spk.toString());
        });
        when(repo.save(any(VoiceProfileEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        VoiceProfileResponse created = service.create(
                1L, "我的原声", "本人日常音色", "sample.webm", new byte[] {10, 20, 30, 40}
        );

        assertThat(created.name()).isEqualTo("我的原声");
        assertThat(created.voiceprintReady()).isTrue();
        assertThat(created.status()).isEqualTo(VoiceProfileEntity.STATUS_READY);
        assertThat(Files.exists(Path.of(created.audioPath()))).isTrue();
        assertThat(Files.exists(Path.of(created.audioPath() + ".spk.pt"))).isTrue();

        // 重命名校验
        VoiceProfileEntity stored = VoiceProfileEntity.create(1L, "我的原声", "", created.audioPath(), created.createdAt());
        when(repo.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(stored));
        when(repo.existsByUserIdAndNameAndIdNot(1L, "深夜电台音", 10L)).thenReturn(false);

        VoiceProfileResponse renamed = service.update(1L, 10L, new UpdateVoiceProfileRequest("深夜电台音", "低沉"));
        assertThat(renamed.name()).isEqualTo("深夜电台音");

        // 删除时一并清理磁盘干声与 .spk.pt 声纹缓存
        service.delete(1L, 10L);
        verify(repo).delete(stored);
        assertThat(Files.exists(Path.of(created.audioPath()))).isFalse();
        assertThat(Files.exists(Path.of(created.audioPath() + ".spk.pt"))).isFalse();
    }

    @Test
    void rejectsDuplicateNameForSameUser() {
        VoiceProfileRepository repo = mock(VoiceProfileRepository.class);
        SpeechGateway speechGateway = mock(SpeechGateway.class);
        VoiceProfileService service = new VoiceProfileService(repo, speechGateway, tempDir);

        when(repo.existsByUserIdAndName(1L, "我的原声")).thenReturn(true);

        assertThatThrownBy(() -> service.create(1L, "我的原声", "", "a.wav", new byte[] {1, 2}))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("声纹名称已存在");
    }
}

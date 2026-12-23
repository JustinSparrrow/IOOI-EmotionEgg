package com.iooi.device.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenService;
import com.iooi.common.web.ApiException;
import com.iooi.device.dto.BindDeviceRequest;
import com.iooi.device.dto.BindDeviceResponse;
import com.iooi.device.dto.DeviceStatusResponse;
import com.iooi.device.entity.DeviceEntity;
import com.iooi.device.repository.DeviceRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link DeviceService} 与 {@link JpaDeviceTokenAuthenticator} 单元测试。
 */
@ExtendWith(MockitoExtension.class)
class DeviceServiceTest {

    @Mock
    private DeviceRepository deviceRepository;

    private DeviceTokenService deviceTokenService;
    private DeviceService deviceService;
    private JpaDeviceTokenAuthenticator authenticator;

    @BeforeEach
    void setUp() {
        deviceTokenService = new DeviceTokenService();
        deviceService = new DeviceService(deviceRepository, deviceTokenService);
        authenticator = new JpaDeviceTokenAuthenticator(deviceTokenService, deviceRepository);
    }

    @Test
    void bindDevicePersistsOnlySha256HashAndReturnsRawTokenOnce() {
        when(deviceRepository.saveAndFlush(any(DeviceEntity.class))).thenAnswer(invocation -> {
            DeviceEntity entity = invocation.getArgument(0);
            ReflectionTestUtils.setField(entity, "id", 7L);
            return entity;
        });

        BindDeviceResponse response = deviceService.bindDevice(42L, new BindDeviceRequest("  卧室情绪蛋  "));

        // 返回给调用方的是明文 egg_... 凭证
        assertThat(response.deviceId()).isEqualTo(7L);
        assertThat(deviceTokenService.isValidFormat(response.deviceToken())).isTrue();

        // 持久化到数据库的是去空格后的设备名和 SHA-256 摘要，绝不存明文
        ArgumentCaptor<DeviceEntity> captor = ArgumentCaptor.forClass(DeviceEntity.class);
        verify(deviceRepository).saveAndFlush(captor.capture());
        DeviceEntity saved = captor.getValue();
        assertThat(saved.getUserId()).isEqualTo(42L);
        assertThat(saved.getName()).isEqualTo("卧室情绪蛋");
        assertThat(saved.getTokenHash()).isEqualTo(deviceTokenService.hashToken(response.deviceToken()));
        assertThat(saved.getTokenHash()).isNotEqualTo(response.deviceToken());
        assertThat(saved.isRevoked()).isFalse();
    }

    @Test
    void revokeDeviceSetsRevokedAtAndIsIdempotent() {
        DeviceEntity device = buildDevice(7L, 42L, "客厅情绪蛋", "a".repeat(64));
        when(deviceRepository.findByIdAndUserId(7L, 42L)).thenReturn(Optional.of(device));

        // 首次撤销写入 revokedAt
        deviceService.revokeDevice(42L, 7L);
        OffsetDateTime firstRevokedAt = device.getRevokedAt();
        assertThat(device.isRevoked()).isTrue();
        assertThat(firstRevokedAt).isNotNull();
        verify(deviceRepository).save(device);

        // 再次撤销保持幂等，不覆盖首次撤销时间
        deviceService.revokeDevice(42L, 7L);
        assertThat(device.getRevokedAt()).isEqualTo(firstRevokedAt);
    }

    @Test
    void revokeAndStatusThrow404WhenDeviceMissingOrOwnedByAnotherUser() {
        when(deviceRepository.findByIdAndUserId(7L, 99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> deviceService.revokeDevice(99L, 7L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThatThrownBy(() -> deviceService.getDeviceStatus(99L, 7L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void getDeviceStatusReflectsRevokedFlag() {
        DeviceEntity active = buildDevice(7L, 42L, "卧室情绪蛋", "b".repeat(64));
        when(deviceRepository.findByIdAndUserId(7L, 42L)).thenReturn(Optional.of(active));

        DeviceStatusResponse before = deviceService.getDeviceStatus(42L, 7L);
        assertThat(before.online()).isFalse();
        assertThat(before.revoked()).isFalse();

        active.revoke(OffsetDateTime.now(ZoneId.of("Asia/Shanghai")));
        DeviceStatusResponse after = deviceService.getDeviceStatus(42L, 7L);
        assertThat(after.revoked()).isTrue();
    }

    @Test
    void authenticatorSkipsDbOnMalformedTokenAndAuthenticatesActiveHash() {
        // 非法格式直接拦截，不查数据库
        assertThat(authenticator.authenticate("egg_too_short")).isEmpty();
        verify(deviceRepository, never()).findByTokenHashAndRevokedAtIsNull(any());

        // 合法格式按 SHA-256 查未撤销记录
        String rawToken = deviceTokenService.generateRawToken();
        String expectedHash = deviceTokenService.hashToken(rawToken);
        DeviceEntity active = buildDevice(7L, 42L, "树莓派情绪蛋", expectedHash);
        when(deviceRepository.findByTokenHashAndRevokedAtIsNull(expectedHash)).thenReturn(Optional.of(active));

        Optional<DevicePrincipal> principal = authenticator.authenticate(rawToken);
        assertThat(principal).contains(new DevicePrincipal(7L, 42L, "树莓派情绪蛋"));
    }

    private DeviceEntity buildDevice(Long id, Long userId, String name, String tokenHash) {
        DeviceEntity entity = new DeviceEntity(userId, name, tokenHash, OffsetDateTime.now(ZoneId.of("Asia/Shanghai")));
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }
}

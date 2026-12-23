package com.iooi.device.service;

import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.DeviceTokenAuthenticator;
import com.iooi.common.security.DeviceTokenService;
import com.iooi.device.repository.DeviceRepository;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 基于数据库 SHA-256 摘要表实现的设备凭证认证器。
 *
 * <p>认证流程：格式预校验 → 计算 SHA-256 摘要 → 查询未撤销记录（{@code revoked_at IS NULL}）。
 * 一旦用户在 App 端撤销设备，下一次硬件请求会立即失效返回 401，无需等待缓存过期。
 */
@Service
public class JpaDeviceTokenAuthenticator implements DeviceTokenAuthenticator {

    private final DeviceTokenService deviceTokenService;
    private final DeviceRepository deviceRepository;

    public JpaDeviceTokenAuthenticator(
            DeviceTokenService deviceTokenService,
            DeviceRepository deviceRepository
    ) {
        this.deviceTokenService = deviceTokenService;
        this.deviceRepository = deviceRepository;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<DevicePrincipal> authenticate(String rawToken) {
        // 先做 O(1) 格式校验，挡掉明显伪造或截断的无效字符串，避免无意义的数据库查询
        if (!deviceTokenService.isValidFormat(rawToken)) {
            return Optional.empty();
        }
        String tokenHash = deviceTokenService.hashToken(rawToken);
        return deviceRepository.findByTokenHashAndRevokedAtIsNull(tokenHash)
                .map(device -> new DevicePrincipal(device.getId(), device.getUserId(), device.getName()));
    }
}

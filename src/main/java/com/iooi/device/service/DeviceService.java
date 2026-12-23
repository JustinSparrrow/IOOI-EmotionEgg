package com.iooi.device.service;

import com.iooi.common.security.DeviceTokenService;
import com.iooi.common.web.ApiException;
import com.iooi.device.dto.BindDeviceRequest;
import com.iooi.device.dto.BindDeviceResponse;
import com.iooi.device.dto.DeviceStatusResponse;
import com.iooi.device.entity.DeviceEntity;
import com.iooi.device.repository.DeviceRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 硬件设备绑定、撤销与状态查询核心业务逻辑。
 */
@Service
public class DeviceService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final DeviceRepository deviceRepository;
    private final DeviceTokenService deviceTokenService;

    public DeviceService(DeviceRepository deviceRepository, DeviceTokenService deviceTokenService) {
        this.deviceRepository = deviceRepository;
        this.deviceTokenService = deviceTokenService;
    }

    /**
     * 为当前用户绑定一台新设备，并签发一次性 {@code egg_...} 明文凭证。
     *
     * <p>数据库只保存明文凭证的 SHA-256 摘要，返回对象中携带唯一一次可见的明文凭证。
     */
    @Transactional
    public BindDeviceResponse bindDevice(Long userId, BindDeviceRequest req) {
        String name = req.name().trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("设备名称不能为空");
        }
        String rawToken = deviceTokenService.generateRawToken();
        String tokenHash = deviceTokenService.hashToken(rawToken);

        DeviceEntity entity = new DeviceEntity(userId, name, tokenHash, OffsetDateTime.now(SHANGHAI));
        DeviceEntity saved = deviceRepository.saveAndFlush(entity);
        return new BindDeviceResponse(saved.getId(), rawToken);
    }

    /**
     * 撤销指定设备的凭证（强制校验归属关系 {@code id + userId}）。
     *
     * <p>若设备不存在或归属于其他用户，统一抛出 404 Not Found，防止攻击者通过状态码差异探测他人设备 ID。
     */
    @Transactional
    public void revokeDevice(Long userId, Long deviceId) {
        DeviceEntity device = deviceRepository.findByIdAndUserId(deviceId, userId)
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        if (!device.isRevoked()) {
            device.revoke(OffsetDateTime.now(SHANGHAI));
            deviceRepository.save(device);
        }
    }

    /**
     * 查询指定设备的在线与撤销状态（强制校验归属关系 {@code id + userId}）。
     */
    @Transactional(readOnly = true)
    public DeviceStatusResponse getDeviceStatus(Long userId, Long deviceId) {
        DeviceEntity device = deviceRepository.findByIdAndUserId(deviceId, userId)
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        // 阶段 1 聚焦 HTTP 幂等上报与对话主链路，设备 WebSocket 在线心跳暂缓，online 固定为 false
        return new DeviceStatusResponse(false, device.isRevoked());
    }
}

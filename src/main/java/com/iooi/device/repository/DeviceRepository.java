package com.iooi.device.repository;

import com.iooi.device.entity.DeviceEntity;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 硬件设备数据访问层。
 */
public interface DeviceRepository extends JpaRepository<DeviceEntity, Long> {

    /**
     * 按设备主键与所属用户联合查询，强制绑定 user_id 防止跨用户越权访问或撤销。
     */
    Optional<DeviceEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * 按 SHA-256 凭证摘要查询尚未撤销的有效设备，用于硬件 Bearer Token 实时鉴权。
     */
    Optional<DeviceEntity> findByTokenHashAndRevokedAtIsNull(String tokenHash);
}

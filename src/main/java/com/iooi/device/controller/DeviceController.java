package com.iooi.device.controller;

import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import com.iooi.device.dto.BindDeviceRequest;
import com.iooi.device.dto.BindDeviceResponse;
import com.iooi.device.dto.DeviceStatusResponse;
import com.iooi.device.service.DeviceService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 硬件设备管理接口（对应 docs/API.md §2.3，全部由用户 JWT {@code ROLE_USER} 保护）。
 */
@RestController
@RequestMapping("/api/devices")
public class DeviceController {

    private final DeviceService deviceService;

    public DeviceController(DeviceService deviceService) {
        this.deviceService = deviceService;
    }

    /**
     * 绑定新设备并签发一次性明文凭证。
     *
     * <p>返回 {@code 201 Created} 并显式设置 {@code Cache-Control: no-store}，
     * 防止代理服务器或浏览器缓存包含一次性明文 {@code device_token} 的响应体。
     */
    @PostMapping
    public ResponseEntity<BindDeviceResponse> bindDevice(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody BindDeviceRequest req
    ) {
        BindDeviceResponse response = deviceService.bindDevice(requireUserId(principal), req);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    /**
     * 撤销设备凭证：成功后返回 {@code 204 No Content}，此后该设备的 {@code egg_...} 凭证立刻失效。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revokeDevice(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long deviceId
    ) {
        deviceService.revokeDevice(requireUserId(principal), deviceId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 查看当前用户指定设备的状态（在线/是否已撤销）。
     */
    @GetMapping("/{id}/status")
    public DeviceStatusResponse getStatus(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("id") Long deviceId
    ) {
        return deviceService.getDeviceStatus(requireUserId(principal), deviceId);
    }

    /**
     * 防御性校验用户主体，确保所有设备操作强绑定当前 JWT 所属 userId。
     */
    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }
}

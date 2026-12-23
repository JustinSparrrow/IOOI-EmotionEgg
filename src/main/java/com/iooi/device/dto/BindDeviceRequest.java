package com.iooi.device.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 绑定新情绪蛋设备的请求体（对应 {@code POST /api/devices}）。
 */
public record BindDeviceRequest(
        @NotBlank(message = "设备名称不能为空")
        @Size(max = 80, message = "设备名称不能超过 80 字符")
        String name
) {}

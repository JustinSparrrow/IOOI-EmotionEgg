package com.iooi.device.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 绑定新设备成功后的响应体。
 *
 * <p>注意：{@code device_token} 明文仅在本次响应返回一次，服务端只持久化其 SHA-256 摘要，
 * 因此调用方（树莓派/前端配网流程）需妥善保存该凭证，丢失后需重新绑定并撤销旧设备。
 */
public record BindDeviceResponse(
        @JsonProperty("device_id")
        Long deviceId,

        @JsonProperty("device_token")
        String deviceToken
) {}

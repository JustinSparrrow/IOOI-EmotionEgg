package com.iooi.device.dto;

/**
 * 设备运行与凭证状态响应体（对应 {@code GET /api/devices/{id}/status}）。
 *
 * @param online  当前是否在线（WebSocket 实时通道暂缓，当前阶段固定返回 {@code false}）
 * @param revoked 设备凭证是否已被撤销
 */
public record DeviceStatusResponse(
        boolean online,
        boolean revoked
) {}

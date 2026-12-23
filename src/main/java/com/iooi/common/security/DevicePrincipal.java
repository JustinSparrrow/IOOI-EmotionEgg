package com.iooi.common.security;

/**
 * 存放于 SecurityContext 中的已认证硬件设备身份（对应 {@code ROLE_DEVICE}）。
 *
 * <p>携带 {@code deviceId} 与所属 {@code userId}，后续设备上报情绪或发起对话时可直接绑定归属用户，
 * 避免重复查表，同时与用户端 {@link UserPrincipal} 在类型和角色上彻底隔离。
 */
public record DevicePrincipal(
        Long deviceId,
        Long userId,
        String deviceName
) {}

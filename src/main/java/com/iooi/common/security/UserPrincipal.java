package com.iooi.common.security;

/**
 * 存放于 SecurityContext 中的已认证用户身份（无状态，不查库即可拿到 userId）。
 */
public record UserPrincipal(
        Long userId,
        String username
) {}

package com.iooi.common.web;

import java.time.OffsetDateTime;
import java.time.ZoneId;

/**
 * 统一错误响应体（与 docs/API.md 契约保持一致）。
 */
public record ApiError(
        String code,
        String message,
        OffsetDateTime timestamp
) {
    private static final ZoneId SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai");

    public static ApiError of(String code, String message) {
        return new ApiError(code, message, OffsetDateTime.now(SHANGHAI_ZONE));
    }
}

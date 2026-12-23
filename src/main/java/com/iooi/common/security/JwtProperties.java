package com.iooi.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(
        String secret,
        long expireHours
) {
    public JwtProperties {
        if (expireHours <= 0) {
            expireHours = 72;
        }
    }
}

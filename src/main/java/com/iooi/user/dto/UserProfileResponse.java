package com.iooi.user.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.iooi.user.entity.UserEntity;

public record UserProfileResponse(
        Long id,
        String username,
        String email,
        String signature,
        String avatar,
        @JsonProperty("memory_paused")
        boolean memoryPaused
) {
    public static UserProfileResponse from(UserEntity entity) {
        return new UserProfileResponse(
                entity.getId(),
                entity.getUsername(),
                entity.getEmail(),
                entity.getSignature(),
                entity.getAvatar(),
                entity.isMemoryPaused()
        );
    }
}

package com.iooi.user.dto;

import jakarta.validation.constraints.Size;

public record UpdateProfileRequest(
        @Size(max = 255, message = "个性签名不能超过 255 字符")
        String signature,

        @Size(max = 512, message = "头像地址不能超过 512 字符")
        String avatar
) {}

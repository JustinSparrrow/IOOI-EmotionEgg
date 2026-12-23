package com.iooi.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
        @NotBlank(message = "用户名不能为空")
        @Size(min = 3, max = 64, message = "用户名长度须在 3 到 64 之间")
        String username,

        @Size(max = 128, message = "邮箱长度不能超过 128")
        String email,

        @NotBlank(message = "密码不能为空")
        @Size(min = 6, max = 72, message = "密码长度须在 6 到 72 之间")
        String password
) {}

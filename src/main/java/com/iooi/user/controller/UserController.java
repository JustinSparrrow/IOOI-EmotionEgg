package com.iooi.user.controller;

import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import com.iooi.common.web.MessageResponse;
import com.iooi.user.dto.LoginRequest;
import com.iooi.user.dto.LoginResponse;
import com.iooi.user.dto.RegisterRequest;
import com.iooi.user.dto.UpdateProfileRequest;
import com.iooi.user.dto.UserProfileResponse;
import com.iooi.user.service.UserService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户账号与个人资料接口（对应 docs/API.md §2.2）。
 *
 * <p>路径分为两类：
 * <ul>
 *   <li>无鉴权入口：POST /user/register、POST /user/login</li>
 *   <li>用户 JWT 保护入口：GET /log/user/profile、PUT /log/user/profile（userId 强制取自 JWT Principal，不信任客户端传参）</li>
 * </ul>
 */
@RestController
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    /**
     * 用户注册（无鉴权）。
     *
     * <p>参数经 {@code @Valid} 自动校验，用户名冲突由全局异常处理器转换为 409 Conflict。
     */
    @PostMapping("/user/register")
    public MessageResponse register(@Valid @RequestBody RegisterRequest req) {
        userService.register(req);
        return new MessageResponse("Register success");
    }

    /**
     * 用户登录（无鉴权）：校验账号密码并签发无状态 HS256 JWT。
     */
    @PostMapping("/user/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest req) {
        return userService.login(req);
    }

    /**
     * 获取当前登录用户资料（需携带有效用户 JWT）。
     *
     * <p>userId 强制取自 SecurityContext 中的 {@link UserPrincipal}，不接受前端传参以防越权。
     */
    @GetMapping("/log/user/profile")
    public UserProfileResponse getProfile(@AuthenticationPrincipal UserPrincipal principal) {
        return userService.getProfile(requireUserId(principal));
    }

    /**
     * 更新当前登录用户的个性签名与头像（需携带有效用户 JWT）。
     */
    @PutMapping("/log/user/profile")
    public MessageResponse updateProfile(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody UpdateProfileRequest req
    ) {
        userService.updateProfile(requireUserId(principal), req);
        return new MessageResponse("Profile updated");
    }

    /**
     * 防御性校验认证主体，避免在过滤器未生效的异常路径下出现空指针。
     */
    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }
}

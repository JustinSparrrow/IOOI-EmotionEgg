package com.iooi.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 解析硬件设备 Bearer Token（{@code egg_...}）并注入 {@code ROLE_DEVICE} 的无状态过滤器。
 *
 * <p>职责边界：
 * <ul>
 *   <li>仅处理以 {@code egg_} 开头的 Bearer Token，其余交由前置 {@link JwtAuthenticationFilter} 处理。</li>
 *   <li>认证通过后写入 {@link DevicePrincipal} 与 {@code ROLE_DEVICE}，绝不赋予 {@code ROLE_USER}，
 *       因此硬件设备即使被攻破也无法越权访问用户的设备管理、资料或历史统计接口。</li>
 *   <li>认证失败或设备已撤销时不写入 SecurityContext，由 Spring Security 统一返回 401 JSON。</li>
 * </ul>
 */
public class DeviceAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final DeviceTokenAuthenticator authenticator;

    public DeviceAuthenticationFilter(DeviceTokenAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        // 若前置过滤器（如 JWT 过滤器）已建立认证上下文，则直接放行不再覆盖
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header != null && header.startsWith(BEARER_PREFIX)) {
                String token = header.substring(BEARER_PREFIX.length()).trim();
                if (token.startsWith(DeviceTokenService.TOKEN_PREFIX)) {
                    authenticator.authenticate(token).ifPresent(principal -> {
                        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                                principal,
                                null,
                                List.of(new SimpleGrantedAuthority("ROLE_DEVICE"))
                        );
                        SecurityContextHolder.getContext().setAuthentication(auth);
                    });
                }
            }
        }
        filterChain.doFilter(request, response);
    }
}

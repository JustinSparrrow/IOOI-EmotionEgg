package com.iooi.common.security;

import com.iooi.common.web.ApiError;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 核心双认证安全过滤器链：
     * <ul>
     *   <li>用户端通过 {@link JwtAuthenticationFilter} 获得 {@code ROLE_USER}；</li>
     *   <li>树莓派硬件端通过 {@link DeviceAuthenticationFilter} 获得 {@code ROLE_DEVICE}；</li>
     *   <li>两类路由按角色严格隔离，未认证返回 401，角色越权返回 403，均输出统一 {@link ApiError} JSON。</li>
     * </ul>
     */
    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtService jwtService,
            ObjectProvider<DeviceTokenAuthenticator> deviceTokenAuthenticatorProvider,
            ObjectMapper objectMapper
    ) throws Exception {
        // 允许不涉及设备鉴权的纯 WebMvc 切片测试按需不装配 DeviceTokenAuthenticator
        DeviceTokenAuthenticator deviceAuthenticator = deviceTokenAuthenticatorProvider
                .getIfAvailable(() -> rawToken -> Optional.empty());

        return http
                // 开启规范 CORS（允许本地开发端口如 IDEA 63342 / Vue 5173 跨域调试）
                .cors(Customizer.withDefaults())
                // 纯无状态 Bearer Token API 不使用 Cookie 会话，关闭 CSRF / Session / 表单登录
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 放行 Servlet 异步派发（SseEmitter.complete() 触发）与内部错误页派发，避免 SSE 结束时报 Access Denied
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/", "/healthz", "/actuator/health", "/actuator/info",
                                "/agent-playground.html", "/agent-admin.html", "/favicon.ico", "/api/agent/roster"
                        ).permitAll()
                        .requestMatchers(HttpMethod.POST, "/user/register", "/user/login").permitAll()
                        // 硬件设备 Bearer Token 专属路由（ROLE_DEVICE）
                        .requestMatchers(HttpMethod.POST,
                                "/api/emotion/upload", "/api/agent/turns",
                                "/api/agent/discussions/stream", "/api/agent/voice/stream"
                        ).hasRole("DEVICE")
                        // TTS 试听允许用户管理页与设备端调用
                        .requestMatchers(HttpMethod.POST, "/api/agent/tts").hasAnyRole("USER", "DEVICE")
                        // 用户 JWT 专属路由（ROLE_USER）
                        .requestMatchers("/log/**").hasRole("USER")
                        .requestMatchers("/api/devices/**").hasRole("USER")
                        .requestMatchers("/api/emotion/all", "/api/emotion-years", "/api/emotions/**").hasRole("USER")
                        .requestMatchers("/api/reports/**").hasRole("USER")
                        .requestMatchers("/api/agent/runs/**", "/api/agent/memories/**", "/api/agent/memory-preference").hasRole("USER")
                        .requestMatchers("/api/agent/roster/**").hasRole("USER")
                        .requestMatchers("/api/voice-profiles/**").hasRole("USER")
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                writeError(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "未认证或令牌无效"))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeError(response, objectMapper, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "无权访问该资源"))
                )
                .addFilterBefore(new JwtAuthenticationFilter(jwtService), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new DeviceAuthenticationFilter(deviceAuthenticator), UsernamePasswordAuthenticationFilter.class)
                // 在进入 Controller 反序列化之前拦截超过 128 KB 的设备上报请求，防恶意大包消耗内存
                .addFilterAfter(uploadBodySizeLimitFilter(objectMapper), DeviceAuthenticationFilter.class)
                .build();
    }

    /**
     * 设备上报接口请求体大小护栏（≤ 128 KB），在 Jackson 反序列化和 @Valid 之前前置拦截。
     */
    private OncePerRequestFilter uploadBodySizeLimitFilter(ObjectMapper objectMapper) {
        final long maxBytes = 128L * 1024L;
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request,
                    HttpServletResponse response,
                    FilterChain filterChain
            ) throws ServletException, IOException {
                String path = request.getRequestURI();
                boolean isUploadPath = HttpMethod.POST.matches(request.getMethod())
                        && ("/api/emotion/upload".equals(path)
                                || "/api/agent/turns".equals(path)
                                || "/api/agent/discussions/stream".equals(path));
                if (isUploadPath && request.getContentLengthLong() > maxBytes) {
                    writeError(response, objectMapper, 413, "PAYLOAD_TOO_LARGE", "请求体大小不能超过 128 KB");
                    return;
                }
                filterChain.doFilter(request, response);
            }
        };
    }

    /**
     * 本地开发与前后端分离 CORS 配置（允许 localhost / 127.0.0.1 任意端口访问，便于 IDEA 预览与独立前端联调）。
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(List.of("http://localhost:*", "http://127.0.0.1:*"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("Retry-After", "Cache-Control", "X-Speech-Engine"));
        config.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    private void writeError(
            HttpServletResponse response,
            ObjectMapper objectMapper,
            int status,
            String code,
            String message
    ) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ApiError.of(code, message));
    }
}

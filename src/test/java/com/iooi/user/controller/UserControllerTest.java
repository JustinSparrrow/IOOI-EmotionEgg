package com.iooi.user.controller;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iooi.common.security.JwtService;
import com.iooi.common.security.SecurityConfig;
import com.iooi.common.web.ApiException;
import com.iooi.common.web.GlobalExceptionHandler;
import com.iooi.user.dto.LoginRequest;
import com.iooi.user.dto.LoginResponse;
import com.iooi.user.dto.RegisterRequest;
import com.iooi.user.dto.UpdateProfileRequest;
import com.iooi.user.dto.UserProfileResponse;
import com.iooi.user.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(UserController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@TestPropertySource(properties = {
        "app.jwt.secret=iooi-controller-test-secret-key-at-least-32-bytes!",
        "app.jwt.expire-hours=72"
})
class UserControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private UserService userService;

    @Test
    void registerSucceedsWithoutToken() throws Exception {
        doNothing().when(userService).register(any(RegisterRequest.class));

        mockMvc.perform(post("/user/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"email\":\"a@example.com\",\"password\":\"secret123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Register success"));

        verify(userService).register(new RegisterRequest("alice", "a@example.com", "secret123"));
    }

    @Test
    void registerReturns400WhenValidationFails() throws Exception {
        mockMvc.perform(post("/user/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"al\",\"password\":\"123\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message", containsString("username")));
    }

    @Test
    void registerReturns409WhenUsernameDuplicate() throws Exception {
        doThrow(ApiException.conflict("用户名已存在"))
                .when(userService).register(any(RegisterRequest.class));

        mockMvc.perform(post("/user/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"secret123\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("用户名已存在"));
    }

    @Test
    void loginReturnsTokenWithoutAuthHeader() throws Exception {
        when(userService.login(new LoginRequest("alice", "secret123")))
                .thenReturn(new LoginResponse("jwt-token-value"));

        mockMvc.perform(post("/user/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"secret123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("jwt-token-value"));
    }

    @Test
    void loginReturns401OnBadCredentials() throws Exception {
        when(userService.login(any(LoginRequest.class)))
                .thenThrow(ApiException.unauthorized("用户名或密码错误"));

        mockMvc.perform(post("/user/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("用户名或密码错误"));
    }

    @Test
    void getProfileReturns401WithoutToken() throws Exception {
        mockMvc.perform(get("/log/user/profile"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void getProfileReturns401ForDeviceTokenOrMalformedJwt() throws Exception {
        mockMvc.perform(get("/log/user/profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer egg_0123456789abcdef"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/log/user/profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not.a.valid.jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void getProfileReturnsProfileForAuthenticatedJwtUser() throws Exception {
        String jwt = jwtService.issueUserToken(42L, "alice");
        when(userService.getProfile(42L)).thenReturn(new UserProfileResponse(
                42L, "alice", "a@example.com", "今天也要开心", "https://img.test/a.png", false
        ));

        mockMvc.perform(get("/log/user/profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(42))
                .andExpect(jsonPath("$.username").value("alice"))
                .andExpect(jsonPath("$.email").value("a@example.com"))
                .andExpect(jsonPath("$.signature").value("今天也要开心"))
                .andExpect(jsonPath("$.avatar").value("https://img.test/a.png"))
                .andExpect(jsonPath("$.memory_paused").value(false));
    }

    @Test
    void updateProfileSucceedsForAuthenticatedJwtUser() throws Exception {
        String jwt = jwtService.issueUserToken(42L, "alice");
        doNothing().when(userService).updateProfile(eq(42L), any(UpdateProfileRequest.class));

        mockMvc.perform(put("/log/user/profile")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"signature\":\"元气满满\",\"avatar\":\"https://img.test/b.png\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Profile updated"));

        verify(userService).updateProfile(42L, new UpdateProfileRequest("元气满满", "https://img.test/b.png"));
    }
}

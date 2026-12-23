package com.iooi.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iooi.common.security.JwtService;
import com.iooi.common.web.ApiException;
import com.iooi.user.dto.LoginRequest;
import com.iooi.user.dto.LoginResponse;
import com.iooi.user.dto.RegisterRequest;
import com.iooi.user.dto.UpdateProfileRequest;
import com.iooi.user.dto.UserProfileResponse;
import com.iooi.user.entity.UserEntity;
import com.iooi.user.repository.UserRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private JwtService jwtService;

    private PasswordEncoder passwordEncoder;
    private UserService userService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder();
        userService = new UserService(userRepository, passwordEncoder, jwtService);
    }

    @Test
    void registerHashesPasswordAndSavesTrimmedFields() {
        when(userRepository.existsByUsername("alice")).thenReturn(false);

        userService.register(new RegisterRequest("  alice  ", "  a@example.com  ", "secret123"));

        ArgumentCaptor<UserEntity> captor = ArgumentCaptor.forClass(UserEntity.class);
        verify(userRepository).saveAndFlush(captor.capture());
        UserEntity saved = captor.getValue();
        assertThat(saved.getUsername()).isEqualTo("alice");
        assertThat(saved.getEmail()).isEqualTo("a@example.com");
        assertThat(saved.getPasswordHash()).isNotEqualTo("secret123");
        assertThat(passwordEncoder.matches("secret123", saved.getPasswordHash())).isTrue();
    }

    @Test
    void registerThrows400WhenTrimmedUsernameTooShort() {
        assertThatThrownBy(() -> userService.register(new RegisterRequest("  ab ", "", "secret123")))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        verify(userRepository, never()).saveAndFlush(any());
    }

    @Test
    void registerThrows409WhenUsernameAlreadyExists() {
        when(userRepository.existsByUsername("alice")).thenReturn(true);

        assertThatThrownBy(() -> userService.register(new RegisterRequest("alice", "a@example.com", "secret123")))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.CONFLICT);

        verify(userRepository, never()).saveAndFlush(any());
    }

    @Test
    void registerTranslatesUniqueConstraintRaceTo409() {
        when(userRepository.existsByUsername("alice")).thenReturn(false);
        when(userRepository.saveAndFlush(any(UserEntity.class)))
                .thenThrow(new DataIntegrityViolationException("uk_users_username"));

        assertThatThrownBy(() -> userService.register(new RegisterRequest("alice", null, "secret123")))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void loginReturnsJwtWhenCredentialsMatch() {
        UserEntity user = buildUser(10L, "alice", passwordEncoder.encode("secret123"));
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));
        when(jwtService.issueUserToken(10L, "alice")).thenReturn("mock.jwt.token");

        LoginResponse response = userService.login(new LoginRequest(" alice ", "secret123"));

        assertThat(response.token()).isEqualTo("mock.jwt.token");
    }

    @Test
    void loginThrows401WhenPasswordIsWrong() {
        UserEntity user = buildUser(10L, "alice", passwordEncoder.encode("secret123"));
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> userService.login(new LoginRequest("alice", "wrong-pass")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(apiEx.getMessage()).isEqualTo("用户名或密码错误");
                });
    }

    @Test
    void getProfileReturnsUserFieldsAndThrows404WhenMissing() {
        UserEntity user = buildUser(10L, "alice", "hash");
        user.updateProfile("今天也要开心", "https://cdn.example.com/a.png", OffsetDateTime.now(ZoneId.of("Asia/Shanghai")));
        when(userRepository.findById(10L)).thenReturn(Optional.of(user));
        when(userRepository.findById(99L)).thenReturn(Optional.empty());

        UserProfileResponse profile = userService.getProfile(10L);
        assertThat(profile.id()).isEqualTo(10L);
        assertThat(profile.username()).isEqualTo("alice");
        assertThat(profile.signature()).isEqualTo("今天也要开心");
        assertThat(profile.avatar()).isEqualTo("https://cdn.example.com/a.png");
        assertThat(profile.memoryPaused()).isFalse();

        assertThatThrownBy(() -> userService.getProfile(99L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void updateProfileUpdatesSignatureAndAvatar() {
        UserEntity user = buildUser(10L, "alice", "hash");
        when(userRepository.findById(10L)).thenReturn(Optional.of(user));

        userService.updateProfile(10L, new UpdateProfileRequest("  保持微笑  ", "  https://img.test/1.png  "));

        assertThat(user.getSignature()).isEqualTo("保持微笑");
        assertThat(user.getAvatar()).isEqualTo("https://img.test/1.png");
        verify(userRepository).save(user);
    }

    private UserEntity buildUser(Long id, String username, String passwordHash) {
        UserEntity entity = new UserEntity(
                username,
                username + "@example.com",
                passwordHash,
                OffsetDateTime.now(ZoneId.of("Asia/Shanghai"))
        );
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }
}

package com.iooi.user.service;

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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public UserService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public void register(RegisterRequest req) {
        String username = req.username().trim();
        if (username.length() < 3) {
            throw ApiException.badRequest("用户名长度须在 3 到 64 之间");
        }
        if (userRepository.existsByUsername(username)) {
            throw ApiException.conflict("用户名已存在");
        }
        String email = req.email() == null ? "" : req.email().trim();
        String hash = passwordEncoder.encode(req.password());
        UserEntity entity = new UserEntity(username, email, hash, OffsetDateTime.now(SHANGHAI));
        try {
            userRepository.saveAndFlush(entity);
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("用户名已存在");
        }
    }

    @Transactional(readOnly = true)
    public LoginResponse login(LoginRequest req) {
        String username = req.username().trim();
        UserEntity user = userRepository.findByUsername(username)
                .orElseThrow(() -> ApiException.unauthorized("用户名或密码错误"));
        if (!passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw ApiException.unauthorized("用户名或密码错误");
        }
        String jwt = jwtService.issueUserToken(user.getId(), user.getUsername());
        return new LoginResponse(jwt);
    }

    @Transactional(readOnly = true)
    public UserProfileResponse getProfile(Long userId) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("用户不存在"));
        return UserProfileResponse.from(user);
    }

    @Transactional
    public void updateProfile(Long userId, UpdateProfileRequest req) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("用户不存在"));
        String signature = req.signature() == null ? "" : req.signature().trim();
        String avatar = req.avatar() == null ? "" : req.avatar().trim();
        user.updateProfile(signature, avatar, OffsetDateTime.now(SHANGHAI));
        userRepository.save(user);
    }
}

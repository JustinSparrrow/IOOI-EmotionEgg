package com.iooi.common.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * HS256 JWT 签发与校验服务。
 *
 * <p>安全基线：
 * <ul>
 *   <li>启动阶段校验密钥长度不少于 32 字节（256-bit），不合规直接 fail-fast。</li>
 *   <li>强制校验算法为 HS256，防止 alg=none 或算法降级攻击。</li>
 *   <li>强制校验 token_type="user"，与设备凭证彻底隔离。</li>
 * </ul>
 */
@Service
public class JwtService {

    private static final String CLAIM_USERNAME = "username";
    private static final String CLAIM_TOKEN_TYPE = "token_type";
    private static final String TOKEN_TYPE_USER = "user";

    private final byte[] secretBytes;
    private final long expireHours;
    private final Clock clock;

    @Autowired
    public JwtService(JwtProperties properties) {
        this(properties, Clock.systemUTC());
    }

    JwtService(JwtProperties properties, Clock clock) {
        if (properties.secret() == null || properties.secret().getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("app.jwt.secret must be at least 32 bytes for HS256");
        }
        this.secretBytes = properties.secret().getBytes(StandardCharsets.UTF_8);
        this.expireHours = properties.expireHours();
        this.clock = clock;
    }

    public String issueUserToken(Long userId, String username) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(expireHours, ChronoUnit.HOURS);

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(String.valueOf(userId))
                .claim(CLAIM_USERNAME, username)
                .claim(CLAIM_TOKEN_TYPE, TOKEN_TYPE_USER)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(expiresAt))
                .build();

        SignedJWT signedJWT = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            signedJWT.sign(new MACSigner(secretBytes));
            return signedJWT.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign JWT", ex);
        }
    }

    public Optional<UserPrincipal> verifyUserToken(String token) {
        try {
            SignedJWT signedJWT = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(signedJWT.getHeader().getAlgorithm())) {
                return Optional.empty();
            }
            if (!signedJWT.verify(new MACVerifier(secretBytes))) {
                return Optional.empty();
            }

            JWTClaimsSet claims = signedJWT.getJWTClaimsSet();
            Date expiration = claims.getExpirationTime();
            if (expiration == null || !expiration.toInstant().isAfter(clock.instant())) {
                return Optional.empty();
            }
            if (!TOKEN_TYPE_USER.equals(claims.getStringClaim(CLAIM_TOKEN_TYPE))) {
                return Optional.empty();
            }

            Long userId = Long.valueOf(claims.getSubject());
            String username = claims.getStringClaim(CLAIM_USERNAME);
            if (username == null || username.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new UserPrincipal(userId, username));
        } catch (ParseException | JOSEException | NumberFormatException ex) {
            return Optional.empty();
        }
    }
}

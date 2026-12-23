package com.iooi.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

    private static final String VALID_SECRET = "iooi-test-jwt-secret-key-at-least-32-bytes!";
    private static final String OTHER_SECRET = "another-different-secret-key-at-least-32-bytes!";

    @Test
    void rejectsSecretShorterThan32Bytes() {
        assertThatThrownBy(() -> new JwtService(new JwtProperties("too-short-secret", 72)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
    }

    @Test
    void issuesAndVerifiesValidUserToken() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-24T01:00:00Z"), ZoneOffset.UTC);
        JwtService jwtService = new JwtService(new JwtProperties(VALID_SECRET, 2), fixedClock);

        String token = jwtService.issueUserToken(42L, "alice");
        Optional<UserPrincipal> principal = jwtService.verifyUserToken(token);

        assertThat(principal).contains(new UserPrincipal(42L, "alice"));
    }

    @Test
    void rejectsExpiredToken() {
        Instant issuedAt = Instant.parse("2026-12-24T01:00:00Z");
        JwtService issuer = new JwtService(
                new JwtProperties(VALID_SECRET, 1),
                Clock.fixed(issuedAt, ZoneOffset.UTC)
        );
        JwtService verifierAfterExpiry = new JwtService(
                new JwtProperties(VALID_SECRET, 1),
                Clock.fixed(issuedAt.plusSeconds(3601), ZoneOffset.UTC)
        );

        String token = issuer.issueUserToken(42L, "alice");

        assertThat(verifierAfterExpiry.verifyUserToken(token)).isEmpty();
    }

    @Test
    void rejectsTokenSignedWithDifferentSecret() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-24T01:00:00Z"), ZoneOffset.UTC);
        JwtService attacker = new JwtService(new JwtProperties(OTHER_SECRET, 72), clock);
        JwtService verifier = new JwtService(new JwtProperties(VALID_SECRET, 72), clock);

        String forged = attacker.issueUserToken(1L, "admin");

        assertThat(verifier.verifyUserToken(forged)).isEmpty();
    }

    @Test
    void rejectsWrongTokenTypeClaim() throws Exception {
        Instant now = Instant.parse("2026-12-24T01:00:00Z");
        JwtService verifier = new JwtService(
                new JwtProperties(VALID_SECRET, 72),
                Clock.fixed(now, ZoneOffset.UTC)
        );

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("42")
                .claim("username", "alice")
                .claim("token_type", "device")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(3600)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(VALID_SECRET.getBytes(StandardCharsets.UTF_8)));

        assertThat(verifier.verifyUserToken(jwt.serialize())).isEmpty();
    }

    @Test
    void rejectsUnsignedPlainJwt() {
        Instant now = Instant.parse("2026-12-24T01:00:00Z");
        JwtService verifier = new JwtService(
                new JwtProperties(VALID_SECRET, 72),
                Clock.fixed(now, ZoneOffset.UTC)
        );

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("42")
                .claim("username", "alice")
                .claim("token_type", "user")
                .expirationTime(Date.from(now.plusSeconds(3600)))
                .build();
        String algNoneToken = new PlainJWT(new PlainHeader(), claims).serialize();

        assertThat(verifier.verifyUserToken(algNoneToken)).isEmpty();
    }
}

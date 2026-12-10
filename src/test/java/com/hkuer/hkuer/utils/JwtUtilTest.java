package com.hkuer.hkuer.utils;

import com.hkuer.hkuer.service.userface.AuthSessionService;
import com.hkuer.hkuer.service.userface.AuthSessionService.Session;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Verifies signed claims independently of the servlet transport. */
class JwtUtilTest {
    private final String secret = UUID.randomUUID().toString();
    private final String sid = UUID.randomUUID().toString();
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final JwtUtil jwt = new JwtUtil(redis, sessions);

    @BeforeEach
    void initialize() {
        ReflectionTestUtils.setField(jwt, "secret", secret);
        ReflectionTestUtils.setField(jwt, "accessTokenExpiration", 900000L);
        jwt.initialize();
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("auth:password-changed:user")).thenReturn("7");
        when(sessions.isActive(sid, "user")).thenReturn(true);
    }

    @Test
    void issuedAccessTokenCarriesIdentityLifetimeVersionAndUniqueId() {
        var session = new Session(sid, "user", jwt.currentPasswordVersion("user"), System.currentTimeMillis() + 900000L);
        var issued = jwt.issueAccessToken(session);
        var claims = jwt.verifyAccessToken(issued.token());
        assertNotNull(claims);
        assertEquals(claims.getExpiration().getTime(), issued.expiresAt());
        assertEquals("user", claims.getSubject());
        assertEquals(sid, claims.get("sid"));
        assertEquals("7", claims.get("password_version"));
        assertEquals("access", claims.get("token_type"));
        assertEquals(900000L, claims.getExpiration().getTime() - claims.getIssuedAt().getTime());
        UUID.fromString(claims.getId());
        assertNotEquals(claims.getId(), jwt.verifyAccessToken(jwt.generateAccessToken(session)).getId());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"refresh", "ACCESS", "unknown"})
    void requiresExactAccessType(String type) {
        assertNull(jwt.verifyAccessToken(sign(builder().claim("token_type", type), secret)));
    }

    @Test
    void rejectsMissingStaleExpiredOrUntrustedClaims() {
        assertNull(jwt.verifyAccessToken(sign(builder().claim("sid", " "), secret)));
        assertNull(jwt.verifyAccessToken(sign(builder().claim("sid", null), secret)));
        assertNull(jwt.verifyAccessToken(sign(builder().subject(null), secret)));
        assertNull(jwt.verifyAccessToken(sign(builder().expiration(null), secret)));
        assertNull(jwt.verifyAccessToken(sign(builder().expiration(new Date(1000)), secret)));
        assertNull(jwt.verifyAccessToken(sign(builder(), UUID.randomUUID().toString())));
        assertNull(jwt.verifyAccessToken(sign(builder().claim("password_version", "6"), secret)));
        when(redis.opsForValue().get("auth:password-changed:user")).thenReturn(null);
        assertNull(jwt.verifyAccessToken(sign(builder().claim("password_version", null), secret)));
        assertNull(jwt.verifyAccessToken("opaque-credential"));
    }

    @Test
    void requiresSessionOwnedByTheSubject() {
        var token = sign(builder(), secret);
        when(sessions.isActive(sid, "user")).thenReturn(false);
        assertNull(jwt.verifyAccessToken(token));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "short", "your-256-bit-secret-your-256-bit-secret", "private-prefix-your-256-bit-secret-other"})
    void refusesWeakOrLegacySecrets(String value) {
        ReflectionTestUtils.setField(jwt, "secret", value);
        assertThrows(IllegalStateException.class, jwt::initialize);
    }

    @Test
    void measuresSecretLengthInUtf8Bytes() {
        ReflectionTestUtils.setField(jwt, "secret", "é".repeat(16));
        assertDoesNotThrow(jwt::initialize);
    }

    private JwtBuilder builder() {
        return Jwts.builder().subject("user").claim("sid", sid).claim("password_version", "7")
                .claim("token_type", "access").expiration(new Date(System.currentTimeMillis() + 60000));
    }

    private String sign(JwtBuilder builder, String signingKey) {
        return builder.signWith(Keys.hmacShaKeyFor(signingKey.getBytes(StandardCharsets.UTF_8))).compact();
    }
}

package com.hkuer.hkuer.utils;

import com.hkuer.hkuer.service.userface.AuthSessionService;
import com.hkuer.hkuer.service.userface.AuthSessionService.AccessStatus;
import com.hkuer.hkuer.service.userface.AuthSessionService.Session;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

/** Signs access tokens and verifies their live session before exposing any claims. */
@Component
@RequiredArgsConstructor
public class JwtUtil {
    private final StringRedisTemplate redis;
    private final AuthSessionService sessions;

    @Value("${jwt.secret}")
    private String secret;
    @Value("${jwt.expiration:900000}")
    private long accessTokenExpiration;
    private SecretKey key;
    private JwtParser parser;

    @PostConstruct
    void initialize() {
        if (!StringUtils.hasText(secret) || secret.contains("your-256-bit-secret")
                || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("jwt.secret must contain at least 32 UTF-8 bytes and use a private signing key");
        }
        key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        parser = Jwts.parser().verifyWith(key).build();
    }

    public String currentPasswordVersion(String userId) {
        return Objects.toString(redis.opsForValue().get("auth:password-changed:" + userId), "0");
    }

    /** Access token and its signed expiration in epoch milliseconds. */
    public record IssuedAccessToken(String token, long expiresAt) {}

    public String generateAccessToken(Session session) {
        return issueAccessToken(session).token();
    }

    /** Signs the session's password version using the whole-second precision of the JWT exp claim. */
    public IssuedAccessToken issueAccessToken(Session session) {
        Date now = new Date();
        Date expiresAt = Date.from(now.toInstant().plusMillis(accessTokenExpiration).truncatedTo(ChronoUnit.SECONDS));
        String token = Jwts.builder().subject(session.userId())
                .id(UUID.randomUUID().toString())
                .claim("sid", session.sid())
                .claim("token_type", "access")
                .claim("password_version", session.passwordVersion())
                .issuedAt(now).expiration(expiresAt)
                .signWith(key).compact();
        return new IssuedAccessToken(token, expiresAt.getTime());
    }

    /** Preserves single-token issuance for callers that do not need the refresh credential. */
    public String generateAccessToken(String userId) {
        Session session = sessions.newSession(userId, currentPasswordVersion(userId));
        if (sessions.issueRefreshToken(session, null) == null) {
            throw new IllegalStateException("Account state changed during session creation");
        }
        return generateAccessToken(session);
    }

    @Deprecated
    public String generateToken(String userId) {
        return generateAccessToken(userId);
    }

    public record AccessVerification(AccessStatus status, Claims claims) {}
    private static final AccessVerification INVALID = new AccessVerification(AccessStatus.INVALID, null);

    public AccessVerification verifyAccessSession(String token) {
        if (!StringUtils.hasText(token)) return INVALID;
        try {
            Claims claims = parser.parseSignedClaims(token).getPayload();
            String userId = claims.getSubject();
            String sid = claims.get("sid", String.class);
            String version = claims.get("password_version", String.class);
            if (!"access".equals(claims.get("token_type")) || claims.getExpiration() == null
                    || !StringUtils.hasText(userId) || !StringUtils.hasText(sid) || !StringUtils.hasText(version)) {
                return INVALID;
            }
            AccessStatus status = sessions.verifyAccess(sid, userId, version);
            return new AccessVerification(status, status == AccessStatus.OK ? claims : null);
        } catch (JwtException | IllegalArgumentException ex) {
            return INVALID;
        }
    }

    public Claims verifyAccessToken(String token) {
        AccessVerification result = verifyAccessSession(token);
        return result.status() == AccessStatus.OK ? result.claims() : null;
    }
}

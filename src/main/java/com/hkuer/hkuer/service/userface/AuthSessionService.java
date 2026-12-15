package com.hkuer.hkuer.service.userface;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Owns the Redis session records and the active and spent refresh-token indexes. */
@Service
@Slf4j
public class AuthSessionService {
    private static final String SESSION = "auth:session:";
    private static final String ACTIVE = "auth:refresh:";
    private static final String USED = "auth:refresh:used:";
    private static final String USER_SESSIONS = "auth:user-sessions:";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Session(String sid, String userId, String passwordVersion, long expiresAt) {}
    public enum AccessStatus { OK, INVALID, BANNED }

    private static final DefaultRedisScript<Long> VERIFY_ACCESS = new DefaultRedisScript<>("""
            if (redis.call('GET', KEYS[1]) or '0') ~= ARGV[2] then return 1 end
            if redis.call('HGET', KEYS[2], 'userId') ~= ARGV[1] then return 1 end
            if redis.call('EXISTS', KEYS[3]) == 1 then return 2 end
            return 0
            """, Long.class);

    // Read the current digest inside the script so logout cannot miss a simultaneous rotation.
    // Pass the serialized empty key ("") as prefix so custom key serializers (e.g. mesh.redis-prefix) apply uniformly.
    private static final String REVOKE_FUNCTION = """
            local function revoke(prefix, sid)
                local key = prefix .. 'auth:session:' .. sid
                local user, hash = unpack(redis.call('HMGET', key, 'userId', 'refreshHash'))
                if hash then redis.call('DEL', prefix .. 'auth:refresh:' .. hash) end
                if user then redis.call('SREM', prefix .. 'auth:user-sessions:' .. user, sid) end
                redis.call('DEL', key)
                return user
            end
            """;

    // Measure remaining lifetime at the Redis write, including time spent waiting for the script.
    private static final String SESSION_FUNCTIONS = REVOKE_FUNCTION + """
            redis.replicate_commands()
            local function remainingMs(expiresAt)
                local now = redis.call('TIME')
                return (tonumber(expiresAt) or 0) - now[1] * 1000 - math.floor(now[2] / 1000)
            end
            """;

    // Compare the account state again at the write boundary. A concurrent reset or ban wins.
    private static final DefaultRedisScript<Long> SAVE = new DefaultRedisScript<>(SESSION_FUNCTIONS + """
            local sid, user, version, hash, expiresAt, previous = unpack(ARGV)
            if (redis.call('GET', KEYS[4]) or '0') ~= version or redis.call('EXISTS', KEYS[5]) == 1 then
                return 0
            end
            if previous == '' then
                if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            elseif redis.call('HGET', KEYS[1], 'refreshHash') ~= previous then
                return 0
            else
                expiresAt = redis.call('HGET', KEYS[1], 'expiresAt')
            end
            local ttl = remainingMs(expiresAt)
            if ttl <= 0 then
                revoke(KEYS[6], sid)
                return 0
            end
            redis.call('HSET', KEYS[1], 'userId', user, 'refreshHash', hash, 'passwordVersion', version, 'expiresAt', expiresAt)
            redis.call('PEXPIRE', KEYS[1], ttl)
            redis.call('SET', KEYS[2], sid, 'PX', ttl)
            redis.call('SADD', KEYS[3], sid)
            -- An older device must not shorten the index lifetime for a newer login.
            if ttl > redis.call('PTTL', KEYS[3]) then redis.call('PEXPIRE', KEYS[3], ttl) end
            return 1
            """, Long.class);

    // Publish the spent marker in the same operation as GET + DEL, including during rotation.
    private static final DefaultRedisScript<String> CONSUME = new DefaultRedisScript<>(SESSION_FUNCTIONS + """
            local sid = redis.call('GET', KEYS[1])
            if sid then
                redis.call('DEL', KEYS[1])
                local ttl = remainingMs(redis.call('HGET', KEYS[3] .. 'auth:session:' .. sid, 'expiresAt'))
                if ttl <= 0 then
                    revoke(KEYS[3], sid)
                    return nil
                end
                redis.call('SET', KEYS[2], sid, 'PX', ttl)
            end
            return sid
            """, String.class);

    private static final DefaultRedisScript<String> REVOKE =
            new DefaultRedisScript<>(REVOKE_FUNCTION + "return revoke(KEYS[1], ARGV[1])", String.class);
    private static final DefaultRedisScript<Long> REVOKE_ALL = new DefaultRedisScript<>(REVOKE_FUNCTION + """
            for _, sid in ipairs(redis.call('SMEMBERS', KEYS[1])) do revoke(KEYS[2], sid) end
            return redis.call('DEL', KEYS[1])
            """, Long.class);

    private final StringRedisTemplate redis;
    private final long ttlMillis;

    public AuthSessionService(StringRedisTemplate redis, @Value("${jwt.refresh-expiration:604800000}") long ttlMillis) {
        if (ttlMillis <= 0) throw new IllegalArgumentException("Refresh expiration must be positive");
        this.redis = redis;
        this.ttlMillis = ttlMillis;
    }

    /** Creates a fresh session identifier independently of every other login. */
    public Session newSession(String userId, String version) {
        return new Session(UUID.randomUUID().toString(), userId, version, System.currentTimeMillis() + ttlMillis);
    }

    /** Returns the new plaintext credential once. Only its digest crosses the Redis boundary. */
    public String issueRefreshToken(Session session, String previousToken) {
        if (session.expiresAt() <= System.currentTimeMillis()) {
            revokeSession(session.sid());
            return null;
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = digest(token);
        String user = session.userId();
        Long saved = redis.execute(SAVE, List.of(SESSION + session.sid(), ACTIVE + hash, USER_SESSIONS + user,
                        "auth:password-changed:" + user, "user:banned:" + user, ""),
                session.sid(), user, session.passwordVersion(), hash, Long.toString(session.expiresAt()),
                previousToken == null ? "" : digest(previousToken));
        return Long.valueOf(1).equals(saved) ? token : null;
    }

    /** Consumes a credential once. Reuse revokes the whole session, including any successor. */
    public Session consumeRefreshToken(String token) {
        if (!StringUtils.hasText(token)) return null;
        String hash = digest(token);
        String sid = redis.execute(CONSUME, List.of(ACTIVE + hash, USED + hash, ""));
        if (sid == null) {
            String usedSid = redis.opsForValue().get(USED + hash);
            if (usedSid != null) {
                revokeSession(usedSid);
                log.warn("Refresh token reuse detected for session {}", usedSid);
            }
            return null;
        }
        var fields = redis.<String, String>opsForHash().multiGet(SESSION + sid,
                List.of("userId", "refreshHash", "passwordVersion", "expiresAt"));
        long expiresAt = fields.get(3) == null ? 0 : Long.parseLong(fields.get(3));
        if (!hash.equals(fields.get(1)) || !StringUtils.hasText(fields.get(0)) || fields.get(2) == null
                || expiresAt <= System.currentTimeMillis()) {
            revokeSession(sid);
            return null;
        }
        return new Session(sid, fields.get(0), fields.get(2), expiresAt);
    }

    public AccessStatus verifyAccess(String sid, String userId, String passwordVersion) {
        if (!StringUtils.hasText(sid) || !StringUtils.hasText(userId) || !StringUtils.hasText(passwordVersion))
            return AccessStatus.INVALID;
        Long result = redis.execute(VERIFY_ACCESS, List.of("auth:password-changed:" + userId,
                SESSION + sid, "user:banned:" + userId), userId, passwordVersion);
        if (Long.valueOf(0).equals(result)) return AccessStatus.OK;
        return Long.valueOf(2).equals(result) ? AccessStatus.BANNED : AccessStatus.INVALID;
    }

    public boolean isActive(String sid, String userId) {
        return userId.equals(redis.opsForHash().get(SESSION + sid, "userId"));
    }

    /** Resolves either cookie generation so a logout racing rotation still reaches the session. */
    public String sessionForRefreshToken(String token) {
        if (!StringUtils.hasText(token)) return null;
        String hash = digest(token);
        String sid = redis.opsForValue().get(ACTIVE + hash);
        return sid != null ? sid : redis.opsForValue().get(USED + hash);
    }

    /** Returns the revoked owner for presence cleanup. */
    public String revokeSession(String sid) {
        return redis.execute(REVOKE, List.of(""), sid);
    }

    public void revokeAllUserSessions(String userId) {
        redis.execute(REVOKE_ALL, List.of(USER_SESSIONS + userId, ""));
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required", ex);
        }
    }
}

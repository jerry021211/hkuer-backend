package com.hkuer.hkuer.service.userface;

import com.hkuer.hkuer.config.JwtAuthenticationFilter;
import com.hkuer.hkuer.config.MeshDevConfig;
import com.hkuer.hkuer.ratelimit.RedisTestSupport;
import com.hkuer.hkuer.service.userface.AuthSessionService.AccessStatus;
import com.hkuer.hkuer.entity.DTO.LoginResponse;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.service.impl.userface.BanServiceImpl;
import com.hkuer.hkuer.service.impl.userface.MeshAccountService;
import com.hkuer.hkuer.service.impl.userface.UserServiceImpl;
import com.hkuer.hkuer.utils.CookieUtil;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.RSAUtils;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercises the production Lua scripts on an isolated, disposable local redis-server. */
class AuthSessionServiceTest extends RedisTestSupport {
    private static final long TTL = Duration.ofDays(7).toMillis();

    private final String userId = UUID.randomUUID().toString();
    private final UserMapper users = mock(UserMapper.class);
    private final User user = new User();
    private final OnlineService online = mock(OnlineService.class);
    private AuthSessionService sessions;
    private AuthSessionService.Session session;
    private String refresh;
    private JwtUtil jwt;
    private UserServiceImpl service;
    private BanServiceImpl bans;

    @Test
    void verifyAccessChecksVersionOwnershipAndBan() {
        assertAccessStates(redis, sessions, session.sid());
    }

    @Test
    void verifyAccessUsesPrefixedKeysOnly() {
        var prefixed = new MeshDevConfig().stringRedisTemplate(connections, "test:auth:");
        var service = new AuthSessionService(prefixed, TTL);
        var local = service.newSession(userId, "0");
        assertNotNull(service.issueRefreshToken(local, null));
        redis.opsForValue().set("auth:password-changed:" + userId, "unrelated");
        redis.opsForValue().set("user:banned:" + userId, "1");
        assertAccessStates(prefixed, service, local.sid());
    }

    private void assertAccessStates(StringRedisTemplate template, AuthSessionService service, String sid) {
        assertEquals(AccessStatus.INVALID, service.verifyAccess(null, userId, "0"));
        assertEquals(AccessStatus.INVALID, service.verifyAccess(sid, " ", "0"));
        assertEquals(AccessStatus.INVALID, service.verifyAccess(sid, userId, ""));
        assertEquals(AccessStatus.INVALID, service.verifyAccess(sid, "other", "0"));
        assertEquals(AccessStatus.OK, service.verifyAccess(sid, userId, "0"));
        template.opsForValue().set("user:banned:" + userId, "1");
        assertEquals(AccessStatus.BANNED, service.verifyAccess(sid, userId, "0"));
        template.opsForValue().set("auth:password-changed:" + userId, "2");
        assertEquals(AccessStatus.INVALID, service.verifyAccess(sid, userId, "0"));
        service.revokeSession(sid);
        assertEquals(AccessStatus.INVALID, service.verifyAccess(sid, userId, "2"));
    }

    @BeforeEach
    void issueSession() {
        sessions = new AuthSessionService(redis, TTL);
        session = sessions.newSession(userId, "0");
        refresh = sessions.issueRefreshToken(session, null);
        assertNotNull(refresh);
        jwt = new JwtUtil(redis, sessions);
        ReflectionTestUtils.setField(jwt, "secret", UUID.randomUUID().toString());
        ReflectionTestUtils.setField(jwt, "accessTokenExpiration", 900000L);
        ReflectionTestUtils.invokeMethod(jwt, "initialize");
        user.setId(userId);
        user.setUsername("reader");
        when(users.selectById(userId)).thenReturn(user);
        bans = spy(new BanServiceImpl(sessions, users, redis));
        service = new UserServiceImpl(users, null, jwt, null, redis, null, null, bans, sessions, online);
    }

    @Test
    void storesOnlyDigestWithSessionOwnerAndAbsoluteDeadline() throws Exception {
        String hash = digest(refresh);
        assertThat(refresh).matches("[A-Za-z0-9_-]{43}");
        assertEquals(32, Base64.getUrlDecoder().decode(refresh).length);
        assertNull(jwt.verifyAccessToken(refresh));
        assertFalse(sessions.isActive(session.sid(), "other-user"));
        assertEquals(hash, redis.opsForHash().get("auth:session:" + session.sid(), "refreshHash"));
        assertEquals("0", redis.opsForHash().get("auth:session:" + session.sid(), "passwordVersion"));
        assertEquals(session.sid(), redis.opsForValue().get("auth:refresh:" + hash));
        assertFalse(redis.hasKey("auth:refresh:" + refresh));
        assertEquals(Set.of(session.sid()), redis.opsForSet().members("auth:user-sessions:" + userId));
        assertEquals(Long.toString(session.expiresAt()), redis.opsForHash().get("auth:session:" + session.sid(), "expiresAt"));
        assertExpiresAt("auth:refresh:" + hash, session.expiresAt());
        assertExpiresAt("auth:session:" + session.sid(), session.expiresAt());
        assertExpiresAt("auth:user-sessions:" + userId, session.expiresAt());
    }

    @Test
    void rotationPreservesDeadlineAndReuseKillsOnlyTheOriginatingSession() throws Exception {
        var other = sessions.newSession(userId, "0");
        String otherRefresh = sessions.issueRefreshToken(other, null);
        String originalAccess = jwt.generateAccessToken(session);
        // Model an older session with one minute left before its deadline.
        String sessionKey = "auth:session:" + session.sid();
        long expiresAt = System.currentTimeMillis() + Duration.ofMinutes(1).toMillis();
        redis.opsForHash().put(sessionKey, "expiresAt", Long.toString(expiresAt));
        var result = service.refreshToken(refresh);
        assertEquals("200", result.getCode());
        LoginResponse next = (LoginResponse) result.getData();
        assertEquals("reader", next.getUsername());
        verify(users).selectById(userId);
        var claims = jwt.verifyAccessToken(next.getAccessToken());
        assertNotNull(claims);
        assertEquals(session.sid(), claims.get("sid"));
        assertEquals(claims.getExpiration().getTime(), next.getAccessExpiresAt());
        assertNotEquals(originalAccess, next.getAccessToken());
        assertNotEquals(refresh, next.getRefreshToken());
        String usedKey = "auth:refresh:used:" + digest(refresh);
        assertEquals(session.sid(), redis.opsForValue().get(usedKey));
        assertFalse(redis.hasKey("auth:refresh:" + digest(refresh)));
        assertEquals(Long.toString(expiresAt), redis.opsForHash().get(sessionKey, "expiresAt"));
        assertExpiresAt(usedKey, expiresAt);
        assertExpiresAt(sessionKey, expiresAt);
        assertExpiresAt("auth:refresh:" + digest(next.getRefreshToken()), expiresAt);
        assertExpiresAt("auth:user-sessions:" + userId, other.expiresAt());

        assertEquals("401", service.refreshToken(refresh).getCode());
        assertNull(jwt.verifyAccessToken(originalAccess));
        assertNull(jwt.verifyAccessToken(next.getAccessToken()));
        assertNull(sessions.sessionForRefreshToken(next.getRefreshToken()));
        assertEquals(Set.of(other.sid()), redis.opsForSet().members("auth:user-sessions:" + userId));
        assertEquals(other.sid(), sessions.sessionForRefreshToken(otherRefresh));
    }

    @Test
    void expiredDeadlineRejectsRefreshAndRevokesSession() {
        // Keep the keys live so refresh must check the stored deadline.
        redis.opsForHash().put("auth:session:" + session.sid(), "expiresAt", Long.toString(System.currentTimeMillis() - 1));
        assertEquals("401", service.refreshToken(refresh).getCode());
        assertFalse(sessions.isActive(session.sid(), userId));
        assertFalse(redis.hasKey("auth:user-sessions:" + userId));
        assertNull(sessions.sessionForRefreshToken(refresh));
    }

    @Test
    void reuseBetweenConsumeAndCommitPreventsSessionResurrection() {
        var inFlight = sessions.consumeRefreshToken(refresh);
        assertEquals(session, inFlight);
        assertNull(sessions.consumeRefreshToken(refresh));
        assertNull(sessions.issueRefreshToken(inFlight, refresh));
        assertFalse(sessions.isActive(session.sid(), userId));
    }

    @Test
    void accessOnlyLogoutImmediatelyDeniesProtectedRequests() throws Exception {
        String access = jwt.generateAccessToken(session);
        service.logout(access, null);
        verify(online).offline(userId);
        assertNull(sessions.sessionForRefreshToken(refresh));
        var filter = new JwtAuthenticationFilter(jwt, new CookieUtil(), online, users);
        var request = new MockHttpServletRequest("GET", "/post/detail");
        request.setCookies(new Cookie("access_token", access));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Revoked session reached protected endpoint"));
        assertEquals(401, response.getStatus());
    }

    @Test
    void refreshOnlyLogoutAlsoRevokesAndMarksOffline() {
        String access = jwt.generateAccessToken(session);
        service.logout(refresh);
        verify(online).offline(userId);
        assertNull(jwt.verifyAccessToken(access));
        assertEquals("401", service.refreshToken(refresh).getCode());
    }

    @Test
    void banRevokesEveryDeviceAndBlocksRefreshWithAnExistingMarker() {
        var other = sessions.newSession(userId, "0");
        String otherRefresh = sessions.issueRefreshToken(other, null);
        user.setStatus(2);
        user.setBanEndTime(LocalDateTime.now().plusDays(1));
        redis.opsForValue().set("user:banned:" + userId, "1");
        assertEquals("401", service.refreshToken(refresh).getCode());
        assertFalse(sessions.isActive(session.sid(), userId));
        when(users.update(isNull(), any())).thenReturn(1);
        assertEquals("200", bans.banUser(userId, 1).getCode());
        assertNull(sessions.sessionForRefreshToken(otherRefresh));
        assertFalse(sessions.isActive(other.sid(), userId));
        assertFalse(redis.hasKey("auth:user-sessions:" + userId));
    }

    @Test
    void databaseOnlyBanRejectsRefreshRevokesSessionAndRestoresMarker() {
        user.setStatus(2);
        user.setBanEndTime(LocalDateTime.now().plusHours(1));
        String banKey = "user:banned:" + userId;
        assertFalse(redis.hasKey(banKey));

        assertEquals("401", service.refreshToken(refresh).getCode());
        verify(users).selectById(userId);
        verify(bans).syncBanStatusToRedis(user);
        assertFalse(sessions.isActive(session.sid(), userId));
        assertFalse(redis.hasKey("auth:user-sessions:" + userId));
        assertEquals("1", redis.opsForValue().get(banKey));
        assertThat(redis.getExpire(banKey, TimeUnit.SECONDS)).isBetween(1L, 3600L);
    }

    @Test
    void passwordResetChangesVersionAndRemovesSessions() throws Exception {
        String email = "reader@example.com";
        String access = jwt.generateAccessToken(session);
        redis.opsForValue().set("verification:reset:" + email, "123456");
        User account = users.selectById(userId);
        when(users.selectOne(any())).thenReturn(account);
        var accounts = new MeshAccountService(users, service, null, null, redis, sessions);
        accounts.reset(email, "123456", RSAUtils.encrypt("new-password", service.getKeyPair().getPublic()));
        assertNotEquals("0", jwt.currentPasswordVersion(userId));
        assertNull(jwt.verifyAccessToken(access));
        assertNull(sessions.sessionForRefreshToken(refresh));
        assertFalse(sessions.isActive(session.sid(), userId));
    }

    @Test
    void staleVersionOrDigestMismatchRevokesConsumedSession() {
        redis.opsForValue().set("auth:password-changed:" + userId, "1");
        assertEquals("401", service.refreshToken(refresh).getCode());
        verifyNoInteractions(users);
        assertFalse(sessions.isActive(session.sid(), userId));
        var next = sessions.newSession(userId, "1");
        String token = sessions.issueRefreshToken(next, null);
        redis.opsForHash().put("auth:session:" + next.sid(), "refreshHash", "mismatch");
        assertEquals("401", service.refreshToken(token).getCode());
        assertFalse(sessions.isActive(next.sid(), userId));
    }

    @Test
    void prefixedRedisKeySerializerSupportsRotationReuseAndRevocation() throws Exception {
        var prefixedRedis = new MeshDevConfig().stringRedisTemplate(connections, "hkuer:mesh:test:");

        AuthSessionService prefixedSessions = new AuthSessionService(prefixedRedis, TTL);
        var first = prefixedSessions.newSession(userId, "0");
        String firstRefresh = prefixedSessions.issueRefreshToken(first, null);
        assertNotNull(firstRefresh);
        assertTrue(prefixedSessions.isActive(first.sid(), userId));

        // Rotation must read the prefixed session hash inside Lua and retain the spent marker.
        var consumed = prefixedSessions.consumeRefreshToken(firstRefresh);
        assertNotNull(consumed);
        assertEquals(first.sid(), consumed.sid());
        String secondRefresh = prefixedSessions.issueRefreshToken(consumed, firstRefresh);
        assertNotNull(secondRefresh);
        assertEquals(first.sid(), prefixedRedis.opsForValue().get("auth:refresh:used:" + digest(firstRefresh)));

        // Replaying the spent refresh token must revoke the prefixed session and active successor.
        assertNull(prefixedSessions.consumeRefreshToken(firstRefresh));
        assertFalse(prefixedSessions.isActive(first.sid(), userId));
        assertFalse(Boolean.TRUE.equals(prefixedRedis.hasKey("auth:refresh:" + digest(secondRefresh))));

        // Revoking all sessions must clear every prefixed session key for the user.
        var third = prefixedSessions.newSession(userId, "0");
        String thirdRefresh = prefixedSessions.issueRefreshToken(third, null);
        assertNotNull(thirdRefresh);
        prefixedSessions.revokeAllUserSessions(userId);
        assertFalse(prefixedSessions.isActive(third.sid(), userId));
        assertFalse(Boolean.TRUE.equals(prefixedRedis.hasKey("auth:refresh:" + digest(thirdRefresh))));
        assertFalse(Boolean.TRUE.equals(prefixedRedis.hasKey("auth:user-sessions:" + userId)));
    }
    private static String digest(String token) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertExpiresAt(String key, long expiresAt) {
        long before = System.currentTimeMillis();
        Long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
        long after = System.currentTimeMillis();
        // Allow for clock granularity between Redis and the JVM.
        assertThat(ttl).as("remaining lifetime of %s", key)
                .isBetween(expiresAt - after - 1000, expiresAt - before + 1000);
    }
}

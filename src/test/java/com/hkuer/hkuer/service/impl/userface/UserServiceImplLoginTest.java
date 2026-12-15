package com.hkuer.hkuer.service.impl.userface;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.LoginRequest;
import com.hkuer.hkuer.entity.DTO.LoginResponse;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.service.userface.AuthSessionService;
import com.hkuer.hkuer.service.userface.AuthSessionService.Session;
import com.hkuer.hkuer.service.userface.BanService;
import com.hkuer.hkuer.service.userface.MuteService;
import com.hkuer.hkuer.service.userface.OnlineService;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.RSAUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceImplLoginTest {

    @Mock
    private UserMapper userMapper;
    @Mock
    private JwtUtil jwtUtil;
    @Mock
    private MuteService muteService;
    @Mock
    private BanService banService;
    @Mock
    private AuthSessionService authSessionService;
    @Mock
    private OnlineService onlineService;

    private UserServiceImpl userService;
    private String storedHash;

    @BeforeEach
    void setUp() {
        userService = new UserServiceImpl(
                userMapper, null, jwtUtil, null, null, null, muteService, banService, authSessionService, onlineService);
        storedHash = new BCryptPasswordEncoder().encode("secret-123");
    }

    @Test
    void loginDoesNotHoldTransactionOrRowLockAndIssuesSession() throws Exception {
        Method loginMethod = UserServiceImpl.class.getMethod("login", LoginRequest.class);
        assertFalse(loginMethod.isAnnotationPresent(Transactional.class));

        User account = activeUser("u-1", storedHash);
        when(userMapper.selectOne(any())).thenReturn(account);
        when(userMapper.selectById("u-1")).thenReturn(account);
        when(jwtUtil.currentPasswordVersion("u-1")).thenReturn("0");
        when(banService.syncBanStatusToRedis(account)).thenReturn(false);
        when(banService.isBanned("u-1")).thenReturn(false);

        Session session = new Session("sid-1", "u-1", "0", 1_900_000_000_000L);
        when(authSessionService.newSession("u-1", "0")).thenReturn(session);
        when(authSessionService.issueRefreshToken(session, null)).thenReturn("refresh-1");
        when(jwtUtil.issueAccessToken(session)).thenReturn(new JwtUtil.IssuedAccessToken("access-1", 1_800_000_000_000L));

        Result result = userService.login(encryptedRequest("alice@example.com", "secret-123"));

        assertEquals("200", result.getCode());
        LoginResponse response = assertInstanceOf(LoginResponse.class, result.getData());
        assertEquals("access-1", response.getAccessToken());
        assertEquals("refresh-1", response.getRefreshToken());
        assertEquals("u-1", response.getUserId());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<User>> captor = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(userMapper).selectOne(captor.capture());
        String segment = captor.getValue().getCustomSqlSegment();
        assertFalse(segment.toUpperCase(Locale.ROOT).contains("FOR UPDATE"));
        verify(muteService).syncMuteStatusToRedis("u-1");
        verify(authSessionService, never()).revokeSession(anyString());
    }

    @Test
    void wrongPasswordFailsWithoutRequeryingOrTouchingSessionState() throws Exception {
        User account = activeUser("u-1", storedHash);
        when(userMapper.selectOne(any())).thenReturn(account);
        when(jwtUtil.currentPasswordVersion("u-1")).thenReturn("0");

        Result result = userService.login(encryptedRequest("alice@example.com", "wrong-password"));

        assertEquals("401", result.getCode());
        verify(userMapper, never()).selectById(anyString());
        verifyNoInteractions(banService, muteService, authSessionService);
    }

    @Test
    void concurrentPasswordChangeDuringBcryptRejectsLogin() throws Exception {
        User initial = activeUser("u-1", storedHash);
        User updated = activeUser("u-1", new BCryptPasswordEncoder().encode("new-secret"));
        when(userMapper.selectOne(any())).thenReturn(initial);
        when(userMapper.selectById("u-1")).thenReturn(updated);
        when(jwtUtil.currentPasswordVersion("u-1")).thenReturn("0");

        Result result = userService.login(encryptedRequest("alice@example.com", "secret-123"));

        assertEquals("401", result.getCode());
        verifyNoInteractions(banService, muteService, authSessionService);
    }

    @Test
    void concurrentBanAfterSessionIssuanceRevokesSession() throws Exception {
        User account = activeUser("u-1", storedHash);
        when(userMapper.selectOne(any())).thenReturn(account);
        when(userMapper.selectById("u-1")).thenReturn(account);
        when(jwtUtil.currentPasswordVersion("u-1")).thenReturn("0");
        when(banService.syncBanStatusToRedis(account)).thenReturn(false);
        when(banService.isBanned("u-1")).thenReturn(true);

        Session session = new Session("sid-race", "u-1", "0", 1_900_000_000_000L);
        when(authSessionService.newSession("u-1", "0")).thenReturn(session);
        when(authSessionService.issueRefreshToken(session, null)).thenReturn("refresh-race");

        Result result = userService.login(encryptedRequest("alice@example.com", "secret-123"));

        assertEquals("401", result.getCode());
        verify(authSessionService).revokeSession("sid-race");
        verify(jwtUtil, never()).issueAccessToken(any());
    }

    @Test
    void bannedUserIsRejectedWithBanEndTime() throws Exception {
        User banned = activeUser("u-1", storedHash);
        banned.setStatus(2);
        banned.setBanEndTime(LocalDateTime.of(2026, 12, 31, 12, 0, 0));
        when(userMapper.selectOne(any())).thenReturn(banned);
        when(userMapper.selectById("u-1")).thenReturn(banned);
        when(jwtUtil.currentPasswordVersion("u-1")).thenReturn("0");
        when(banService.syncBanStatusToRedis(banned)).thenReturn(true);

        Result result = userService.login(encryptedRequest("alice@example.com", "secret-123"));

        assertEquals("403", result.getCode());
        assertEquals("账号已被封禁，解封时间：2026-12-31 12:00:00", result.getMsg());
        verifyNoInteractions(muteService, authSessionService);
    }

    private User activeUser(String id, String passwordHash) {
        User user = new User();
        user.setId(id);
        user.setUsername("alice");
        user.setNickname("Alice");
        user.setEmail("alice@example.com");
        user.setPassword(passwordHash);
        user.setStatus(0);
        return user;
    }

    private LoginRequest encryptedRequest(String username, String plainPassword) throws Exception {
        LoginRequest req = new LoginRequest();
        req.setUsername(username);
        req.setPassword(RSAUtils.encrypt(plainPassword, userService.getKeyPair().getPublic()));
        return req;
    }
}

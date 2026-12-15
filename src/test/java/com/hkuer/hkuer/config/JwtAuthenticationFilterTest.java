package com.hkuer.hkuer.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.service.userface.AuthSessionService.AccessStatus;
import com.hkuer.hkuer.service.userface.BanService;
import com.hkuer.hkuer.service.userface.OnlineService;
import com.hkuer.hkuer.utils.CookieUtil;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.UserContext;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {
    private static final JwtUtil.AccessVerification INVALID = new JwtUtil.AccessVerification(AccessStatus.INVALID, null);

    @Mock
    private JwtUtil jwtUtil;
    private final CookieUtil cookieUtil = new CookieUtil();
    @Mock
    private OnlineService onlineService;
    @Mock
    private UserMapper userMapper;
    @Mock
    private FilterChain filterChain;

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void usesJwtSubjectAndIgnoresSpoofedUserIdHeader() throws Exception {
        JwtAuthenticationFilter filter = createFilter();
        MockHttpServletRequest request = request("/post/detail", "valid-token");
        request.addHeader("X-User-Id", "attacker-user");
        MockHttpServletResponse response = new MockHttpServletResponse();

        verifiedUser("jwt-user");
        var bans = mock(BanService.class);
        doAnswer(invocation -> {
            assertEquals("jwt-user", UserContext.getCurrentUserId());
            assertEquals(Boolean.TRUE, request.getAttribute(JwtAuthenticationFilter.BAN_CHECKED_ATTRIBUTE));
            org.junit.jupiter.api.Assertions.assertTrue(new BanInterceptor(bans).preHandle(request, response, this));
            return null;
        }).when(filterChain).doFilter(request, response);

        filter.doFilter(request, response, filterChain);

        verify(onlineService).heartbeat("jwt-user");
        verifyNoInteractions(bans);
        verify(filterChain).doFilter(request, response);
        assertNull(UserContext.getCurrentUserId());
    }

    @Test
    void clearsUserContextWhenAdminAccessIsDenied() throws Exception {
        JwtAuthenticationFilter filter = createFilter();
        MockHttpServletRequest request = request("/console/user/list", "valid-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        User user = new User();
        user.setUsertype(0);

        verifiedUser("normal-user");
        when(userMapper.selectById("normal-user")).thenReturn(user);

        filter.doFilter(request, response, filterChain);

        assertError(response, 403, "权限不足，仅管理员可访问");
        verify(filterChain, never()).doFilter(request, response);
        assertNull(UserContext.getCurrentUserId());
    }

    @Test
    void clearsStaleUserContextWhenTokenIsInvalid() throws Exception {
        JwtAuthenticationFilter filter = createFilter();
        MockHttpServletRequest request = request("/post/detail", "invalid-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        UserContext.setCurrentUserId("stale-user");

        when(jwtUtil.verifyAccessSession("invalid-token")).thenReturn(INVALID);

        filter.doFilter(request, response, filterChain);

        assertError(response, 401, "未登录或Token无效");
        verify(filterChain, never()).doFilter(request, response);
        assertNull(UserContext.getCurrentUserId());
    }

    /** Optional authentication grants identity only after the same verification used on protected routes. */
    @Test
    void publicSessionIgnoresRejectedCredentialsAndStaleContext() throws Exception {
        var request = request("/mesh/public/session", "revoked");
        when(jwtUtil.verifyAccessSession("revoked")).thenReturn(INVALID);
        var response = new MockHttpServletResponse();
        UserContext.setCurrentUserId("stale-user");
        createFilter().doFilter(request, response, (req, res) -> assertNull(UserContext.getCurrentUserId()));
        assertEquals(200, response.getStatus());
        verify(jwtUtil).verifyAccessSession("revoked");
    }

    @Test
    void bannedCookieStopsEvenOptionalAuthentication() throws Exception {
        var request = request("/mesh/public/session", "banned");
        var response = new MockHttpServletResponse();
        UserContext.setCurrentUserId("stale");
        when(jwtUtil.verifyAccessSession("banned")).thenReturn(new JwtUtil.AccessVerification(AccessStatus.BANNED, null));
        createFilter().doFilter(request, response, filterChain);
        assertEquals(403, response.getStatus());
        assertEquals("{\"code\":\"BANNED\",\"msg\":\"账号已被封禁，请联系管理员\",\"message\":\"账号已被封禁，请联系管理员\",\"data\":null}",
                response.getContentAsString());
        assertNull(request.getAttribute(JwtAuthenticationFilter.BAN_CHECKED_ATTRIBUTE));
        assertNull(UserContext.getCurrentUserId());
        verifyNoInteractions(onlineService, filterChain);
    }

    @Test
    void interceptorChecksBanWhenFilterDidNot() throws Exception {
        var bans = mock(BanService.class);
        UserContext.setCurrentUserId("blocked");
        when(bans.isBanned("blocked")).thenReturn(true);
        var response = new MockHttpServletResponse();
        org.junit.jupiter.api.Assertions.assertFalse(new BanInterceptor(bans).preHandle(
                new MockHttpServletRequest(), response, this));
        assertEquals(403, response.getStatus());
    }

    @Test
    void publicSessionRecognizesVerifiedCookie() throws Exception {
        verifiedUser("reader");
        createFilter().doFilter(request("/mesh/public/session", "valid-token"), new MockHttpServletResponse(),
                (req, res) -> assertEquals("reader", UserContext.getCurrentUserId()));
        verify(onlineService).heartbeat("reader");
    }

    @Test
    void bearerRequiresOptInAndCookieTakesPrecedence() throws Exception {
        when(jwtUtil.verifyAccessSession(null)).thenReturn(INVALID);
        when(jwtUtil.verifyAccessSession("revoked")).thenReturn(INVALID);
        var request = new MockHttpServletRequest("GET", "/post/detail");
        request.addHeader("Authorization", "bearer valid-token");
        var filter = createFilter();
        var denied = new MockHttpServletResponse();
        filter.doFilter(request, denied, filterChain);
        assertEquals(401, denied.getStatus());

        ReflectionTestUtils.setField(filter, "allowBearerHeader", true);
        verifiedUser("reader");
        filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> assertEquals("reader", UserContext.getCurrentUserId()));
        request.setCookies(new Cookie("access_token", "revoked"));
        denied = new MockHttpServletResponse();
        filter.doFilter(request, denied, filterChain);
        assertEquals(401, denied.getStatus());
    }

    @Test
    void csrfBootstrapIsPublicWithoutCredentials() throws Exception {
        when(jwtUtil.verifyAccessSession(null)).thenReturn(INVALID);
        var request = new MockHttpServletRequest("GET", "/user/csrf");
        var response = new MockHttpServletResponse();
        createFilter().doFilter(request, response, filterChain);
        verify(filterChain).doFilter(request, response);
        assertEquals(200, response.getStatus());
    }

    @Test
    void disabledDebugRouteIsHiddenBeforeAuthentication() throws Exception {
        var response = new MockHttpServletResponse();
        createFilter().doFilter(new MockHttpServletRequest("GET", "/user/token-info"), response, filterChain);
        assertError(response, 404, "Not Found");
    }

    private void assertError(MockHttpServletResponse response, int status, String message) throws Exception {
        assertEquals(status, response.getStatus());
        var body = new ObjectMapper().readTree(response.getContentAsByteArray());
        assertEquals(Integer.toString(status), body.required("code").textValue());
        assertEquals(message, body.required("msg").textValue());
        assertEquals(message, body.required("message").textValue());
        org.junit.jupiter.api.Assertions.assertTrue(body.required("data").isNull());
    }

    private void verifiedUser(String userId) {
        Claims claims = mock(Claims.class);
        when(jwtUtil.verifyAccessSession("valid-token")).thenReturn(new JwtUtil.AccessVerification(AccessStatus.OK, claims));
        when(claims.getSubject()).thenReturn(userId);
    }

    private JwtAuthenticationFilter createFilter() {
        return new JwtAuthenticationFilter(jwtUtil, cookieUtil, onlineService, userMapper);
    }

    private MockHttpServletRequest request(String path, String token) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRequestURI(path);
        request.setCookies(new Cookie("access_token", token));
        return request;
    }
}

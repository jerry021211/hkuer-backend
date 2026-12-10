package com.hkuer.hkuer.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.UserMapper;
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
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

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
        doAnswer(invocation -> {
            assertEquals("jwt-user", UserContext.getCurrentUserId());
            return null;
        }).when(filterChain).doFilter(request, response);

        filter.doFilter(request, response, filterChain);

        verify(onlineService).heartbeat("jwt-user");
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

        when(jwtUtil.verifyAccessToken("invalid-token")).thenReturn(null);

        filter.doFilter(request, response, filterChain);

        assertError(response, 401, "未登录或Token无效");
        verify(filterChain, never()).doFilter(request, response);
        assertNull(UserContext.getCurrentUserId());
    }

    /** Optional authentication grants identity only after the same verification used on protected routes. */
    @Test
    void publicSessionIgnoresRejectedCredentialsAndStaleContext() throws Exception {
        var request = request("/mesh/public/session", "revoked");
        var response = new MockHttpServletResponse();
        UserContext.setCurrentUserId("stale-user");
        createFilter().doFilter(request, response, (req, res) -> assertNull(UserContext.getCurrentUserId()));
        assertEquals(200, response.getStatus());
        verify(jwtUtil).verifyAccessToken("revoked");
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
        when(jwtUtil.verifyAccessToken("valid-token")).thenReturn(claims);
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

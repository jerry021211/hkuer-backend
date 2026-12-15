package com.hkuer.hkuer.ratelimit;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.controller.userface.*;
import com.hkuer.hkuer.entity.DTO.LoginRequest;
import com.hkuer.hkuer.exception.GlobalExceptionHandler;
import com.hkuer.hkuer.service.impl.userface.MeshAccountService;
import com.hkuer.hkuer.service.userface.*;
import com.hkuer.hkuer.utils.UserContext;
import org.junit.jupiter.api.*;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RateLimitAspectTest {
    private final RedisRateLimiter limiter = mock(RedisRateLimiter.class);
    private final RateLimitAspect aspect = new RateLimitAspect(limiter);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final UserService users = mock(UserService.class);

    @BeforeEach
    void setup() {
        request.setRemoteAddr("192.0.2.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        when(limiter.acquire(anyString(), anyString(), anyInt(), anyInt(), anyLong()))
                .thenReturn(new RedisRateLimiter.Decision(true, 1, 0));
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
        UserContext.clear();
    }

    private <T> T proxy(T controller) {
        var factory = new AspectJProxyFactory(controller);
        factory.addAspect(aspect);
        return factory.getProxy();
    }

    @Test
    void repeatableLoginUsesRemoteIpAndNormalizedDigest() throws Exception {
        request.addHeader("X-Forwarded-For", "198.51.100.1");
        request.addHeader("X-Real-IP", "198.51.100.2");
        var controller = proxy(new UserController(users, null, null));
        var login = new LoginRequest();
        login.setUsername("  User@Example.COM  ");
        when(users.login(login)).thenReturn(Result.error("401", "invalid"));
        controller.login(login, new MockHttpServletResponse());
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("user@example.com".getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        verify(limiter).acquire("login:ip", "ip:192.0.2.1", 30, 30, 60);
        verify(limiter).acquire("login:acct", digest, 10, 10, 60);
        verifyNoMoreInteractions(limiter);
    }

    @Test
    void blankOrMissingParametersSkipOnlyTheAccountRule() {
        when(users.login(any())).thenReturn(Result.error("400", "invalid"));
        var controller = proxy(new UserController(users, null, null));
        controller.login(null, new MockHttpServletResponse());
        var login = new LoginRequest();
        controller.login(login, new MockHttpServletResponse());
        login.setUsername("   ");
        controller.login(login, new MockHttpServletResponse());
        verify(limiter, times(3)).acquire("login:ip", "ip:192.0.2.1", 30, 30, 60);
        verifyNoMoreInteractions(limiter);
    }

    @Test
    void trustedProxyUsesFirstNonblankForwardedThenRealThenRemote() {
        ReflectionTestUtils.setField(aspect, "trustProxy", true);
        var controller = proxy(new LikeController(mock(LikeService.class)));
        request.addHeader("X-Forwarded-For", " , 198.51.100.1, 198.51.100.3");
        request.addHeader("X-Real-IP", " 198.51.100.2 ");
        controller.doLike(1L);
        request.removeHeader("X-Forwarded-For");
        controller.undoLike(1L);
        request.removeHeader("X-Real-IP");
        controller.doLike(1L);
        verify(limiter).acquire("interaction:like", "ip:198.51.100.1", 60, 60, 60);
        verify(limiter).acquire("interaction:like", "ip:198.51.100.2", 60, 60, 60);
        verify(limiter).acquire("interaction:like", "ip:192.0.2.1", 60, 60, 60);
    }

    @Test
    void searchChecksOnlyNonblankKeywordsAndPrefersUser() {
        var controller = proxy(new MeshContentController(mock(MeshContentService.class), null));
        controller.feed("", null, "", "", "", "", null, "latest", 1, 20);
        controller.feed("", "  ", "", "", "", "", null, "latest", 1, 20);
        verifyNoInteractions(limiter);
        controller.feed("", "courses", "", "", "", "", null, "latest", 1, 20);
        UserContext.setCurrentUserId("u1");
        controller.feed("", "courses", "", "", "", "", null, "latest", 1, 20);
        verify(limiter).acquire("content:search", "ip:192.0.2.1", 30, 30, 60);
        verify(limiter).acquire("content:search", "u1", 30, 30, 60);
    }

    @Test
    void accountRecordEmailIsSharedAcrossDifferentCase() {
        var controller = proxy(new MeshAccountController(mock(MeshAccountService.class)));
        UserContext.setCurrentUserId("u1");
        controller.hkuCode(new MeshAccountController.CodeRequest("student@example.com", null, null));
        controller.hkuCode(new MeshAccountController.CodeRequest(" STUDENT@example.com ", null, null));
        var digest = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(limiter, times(2)).acquire("code:hku:user", "u1", 5, 5, 60);
        verify(limiter, times(2)).acquire(eq("code:hku:email"), digest.capture(), eq(3), eq(3), eq(600L));
        assertEquals(digest.getAllValues().getFirst(), digest.getAllValues().getLast());
        assertTrue(digest.getValue().matches("[a-f0-9]{16}"));
    }

    @Test
    void denialReturns429AndCeilingSecondsBeforeCallingController() throws Exception {
        var likes = mock(LikeService.class);
        var controller = proxy(new LikeController(likes));
        when(limiter.acquire("interaction:like", "ip:127.0.0.1", 60, 60, 60))
                .thenReturn(new RedisRateLimiter.Decision(false, 0, 1001));
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/like/do").param("targetId", "1"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "2"))
                .andExpect(jsonPath("$.code").value("429"))
                .andExpect(jsonPath("$.msg").value("操作过于频繁，请稍后再试"));
        verifyNoInteractions(likes);
    }
}

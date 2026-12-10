package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.LoginResponse;
import com.hkuer.hkuer.service.userface.UserService;
import com.hkuer.hkuer.utils.CookieUtil;
import com.hkuer.hkuer.utils.JwtUtil;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Exercises the serialized response and every credential transport through Spring MVC. */
class UserControllerAuthTest {
    private static final long ACCESS_EXPIRES_AT = 1_800_000_000_000L;
    private final UserService service = mock(UserService.class);
    private final UserController controller = new UserController(service, new CookieUtil(), mock(JwtUtil.class));
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(controller, "accessTokenExpiration", 900000L);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void loginSetsBothCookiesAndReturnsProfileAndAccessExpiry() throws Exception {
        when(service.login(any())).thenReturn(credentials());
        verifyCookieOnly(mvc.perform(post("/user/login").contentType("application/json").content("{}")));
    }

    @Test
    void refreshPrefersCookieAndWritesBothRotatedCredentials() throws Exception {
        ReflectionTestUtils.setField(controller, "allowBearerHeader", true);
        when(service.refreshToken("old")).thenReturn(credentials());
        verifyCookieOnly(mvc.perform(post("/user/refresh").cookie(new Cookie("refresh_token", "old"))
                .contentType("application/json").content("{\"refreshToken\":\"body\"}")));
        verify(service, never()).refreshToken("body");
    }

    @Test
    void defaultRefreshRejectsBodyAndClearsCookies() throws Exception {
        verifyRejected(mvc.perform(post("/user/refresh").contentType("application/json")
                .content("{\"refreshToken\":\"body\"}")));
        verifyNoInteractions(service);
    }

    @Test
    void rejectedRefreshClearsBothGenerationsOfCookies() throws Exception {
        when(service.refreshToken("spent")).thenReturn(Result.error("401", "请重新登录"));
        verifyRejected(mvc.perform(post("/user/refresh").cookie(new Cookie("refresh_token", "spent"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"allowBearerHeader", "exposeTokensInBody"})
    void compatibilitySettingsIndependentlyAllowBodyRefresh(String setting) throws Exception {
        ReflectionTestUtils.setField(controller, setting, true);
        when(service.refreshToken("body")).thenReturn(credentials());
        var action = mvc.perform(post("/user/refresh").contentType("application/json")
                .content("{\"refreshToken\":\"body\"}")).andExpect(status().isOk());
        if ("exposeTokensInBody".equals(setting)) {
            action.andExpect(jsonPath("$.data.refreshToken").value("new-refresh"))
                    .andExpect(jsonPath("$.data.accessToken").value("new-access"))
                    .andExpect(jsonPath("$.data.tokenType").value("bearer"));
        } else {
            verifyCookieOnly(action);
        }
    }

    @Test
    void logoutDelegatesBothCookiesAndExpiresThem() throws Exception {
        var result = mvc.perform(post("/user/logout").cookie(new Cookie("access_token", "access"),
                        new Cookie("refresh_token", "refresh")))
                .andExpect(status().isOk()).andReturn();
        verify(service).logout("access", "refresh");
        assertThat(result.getResponse().getHeaders("Set-Cookie")).hasSize(3)
                .allSatisfy(value -> assertThat(value).contains("Max-Age=0"));
    }

    @Test
    void debugEndpointIsHiddenByDefault() throws Exception {
        mvc.perform(get("/user/token-info")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("404")).andExpect(jsonPath("$.msg").value("Not Found"));
    }

    private Result credentials() {
        LoginResponse login = new LoginResponse();
        login.setAccessToken("new-access");
        login.setAccessExpiresAt(ACCESS_EXPIRES_AT);
        login.setRefreshToken("new-refresh");
        login.setRefreshExpiresAt(System.currentTimeMillis() + 1999);
        login.setUserId("u");
        login.setUsername("name");
        login.setNickname("nick");
        return Result.success(login);
    }

    private void verifyCookieOnly(ResultActions action) throws Exception {
        var result = action.andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value("u")).andExpect(jsonPath("$.data.username").value("name"))
                .andExpect(jsonPath("$.data.nickname").value("nick"))
                .andExpect(jsonPath("$.data.accessExpiresAt").value(ACCESS_EXPIRES_AT))
                .andExpect(jsonPath("$.data.tokenType").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.accessToken").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.refreshToken").doesNotHaveJsonPath())
                .andReturn().getResponse();
        assertThat(result.getContentAsString()).doesNotContain("new-access", "new-refresh", "refreshExpiresAt");
        assertThat(result.getHeaders("Set-Cookie")).satisfiesExactly(
                value -> assertThat(value).contains("access_token=new-access;", "HttpOnly"),
                value -> assertThat(value).contains("refresh_token=new-refresh;", "HttpOnly", "Max-Age=1;"));
    }

    private void verifyRejected(ResultActions action) throws Exception {
        var result = action.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("401")).andReturn();
        assertThat(result.getResponse().getHeaders("Set-Cookie")).hasSize(3)
                .allSatisfy(value -> assertThat(value).contains("Max-Age=0"));
    }
}

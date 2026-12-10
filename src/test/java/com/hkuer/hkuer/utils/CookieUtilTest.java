package com.hkuer.hkuer.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import jakarta.servlet.http.Cookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/** Checks cookie paths on the wire, including deletion of pre-upgrade cookies. */
class CookieUtilTest {
    private final CookieUtil cookies = new CookieUtil();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void csrfCookieCarries32RandomBytesAndUsesConfiguredCookiePolicy() {
        ReflectionTestUtils.setField(cookies, "cookieSecure", true);
        ReflectionTestUtils.setField(cookies, "cookieSameSite", "strict");
        ReflectionTestUtils.setField(cookies, "cookieDomain", "example.com");
        ReflectionTestUtils.setField(cookies, "csrfTokenCookie", "custom-csrf");
        String token = cookies.issueCsrfTokenCookie(response);
        assertThat(token).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(cookies.generateCsrfToken());
        assertThat(Base64.getUrlDecoder().decode(token)).hasSize(32);
        assertThat(response.getHeader("Set-Cookie")).startsWith("custom-csrf=" + token + ";")
                .contains("Path=/;", "Domain=example.com", "Max-Age=604800;", "SameSite=Strict", "Secure")
                .doesNotContain("HttpOnly");
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("custom-csrf", token));
        assertThat(cookies.getCsrfTokenFromCookie(request)).isEqualTo(token);
    }

    @Test
    void csrfCookieUsesHostOnlyDefaultsAndAtLeastOneSecond() {
        ReflectionTestUtils.setField(cookies, "refreshExpirationMs", 999L);
        cookies.setCsrfTokenCookie(response, "token");
        assertThat(response.getHeader("Set-Cookie")).startsWith("XSRF-TOKEN=token;")
                .contains("Path=/;", "SameSite=Lax", "Max-Age=1;").doesNotContain("HttpOnly", "Secure", "Domain=");
    }

    @Test
    void bearerRequiresCredentialsAndAuthCookiesAreDetectedByName() {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer  ");
        request.setCookies(new Cookie("XSRF-TOKEN", "token"));
        assertThat(cookies.hasBearerAuthorization(request)).isFalse();
        assertThat(cookies.hasAuthCookies(request)).isFalse();
        request.removeHeader("Authorization");
        request.addHeader("Authorization", "bEaReR token");
        assertThat(cookies.hasBearerAuthorization(request)).isTrue();
        request.setCookies(new Cookie("access_token", ""));
        assertThat(cookies.hasAuthCookies(request)).isTrue();
        request.setCookies(new Cookie("refresh_token", ""));
        assertThat(cookies.hasAuthCookies(request)).isTrue();
        request.setCookies(new Cookie("refresh_token", "  "));
        assertThat(cookies.hasAuthCookies(request)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", "custom-access", "custom-refresh"})
    void rejectsBlankOrCollidingCsrfCookieNames(String name) {
        ReflectionTestUtils.setField(cookies, "ACCESS_TOKEN_COOKIE", "custom-access");
        ReflectionTestUtils.setField(cookies, "REFRESH_TOKEN_COOKIE", "custom-refresh");
        ReflectionTestUtils.setField(cookies, "csrfTokenCookie", name);
        assertThatIllegalStateException().isThrownBy(cookies::validateCookieNames);
    }

    @Test
    void limitsRefreshToUserRoutesAndPreservesHttpOnlySettings() {
        cookies.setAccessTokenCookie(response, "access", 900);
        cookies.setRefreshTokenCookie(response, "refresh", 604800);
        assertThat(response.getHeaders("Set-Cookie")).satisfiesExactly(
                value -> assertThat(value).contains("access_token=access; Path=/;", "Max-Age=900;", "HttpOnly"),
                value -> assertThat(value).contains("refresh_token=refresh; Path=/java/user;", "Max-Age=604800;", "HttpOnly"));
    }

    @Test
    void clearsConfiguredAndLegacyPaths() {
        ReflectionTestUtils.setField(cookies, "refreshPath", "/custom");
        cookies.clearTokenCookies(response);
        assertThat(response.getHeaders("Set-Cookie")).satisfiesExactly(
                value -> assertThat(value).contains("access_token=; Path=/;", "Max-Age=0;"),
                value -> assertThat(value).contains("refresh_token=; Path=/custom;", "Max-Age=0;"),
                value -> assertThat(value).contains("refresh_token=; Path=/;", "Max-Age=0;"));
    }

    @Test
    void blankPathFallsBackToRootWithoutDuplicateDeletion() {
        ReflectionTestUtils.setField(cookies, "refreshPath", " ");
        cookies.clearTokenCookies(response);
        assertThat(response.getHeaders("Set-Cookie")).hasSize(2)
                .allSatisfy(value -> assertThat(value).contains("Path=/;", "Max-Age=0;"));
    }
}

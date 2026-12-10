package com.hkuer.hkuer.utils;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks cookie paths on the wire, including deletion of pre-upgrade cookies. */
class CookieUtilTest {
    private final CookieUtil cookies = new CookieUtil();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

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

package com.hkuer.hkuer.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.utils.CookieUtil;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CsrfProtectionFilterTest {
    private final CookieUtil cookies = new CookieUtil();
    private final AllowedOriginSupport origins = new AllowedOriginSupport(
            " http://localhost:5173, , HTTPS://EXAMPLE.COM:443/, capacitor://localhost, http://localhost:80 ");
    private final CsrfProtectionFilter filter = new CsrfProtectionFilter(cookies, origins, false);
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/user/login");
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD"})
    void safeReadsIssueOneCookieBeforeContinuing(String method) throws Exception {
        request.setMethod(method);
        filter.doFilter(request, response, (req, res) -> {
            Object token = req.getAttribute(CsrfProtectionFilter.CSRF_TOKEN_ATTRIBUTE);
            assertThat(token).isInstanceOf(String.class);
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(response.getHeaders("Set-Cookie")).singleElement().asString().startsWith("XSRF-TOKEN=" + token + ";");
            chain.doFilter(req, res);
        });
        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    void existingCookieIsReusedOnRead() throws Exception {
        request.setMethod("GET");
        request.setCookies(new Cookie("XSRF-TOKEN", "existing"));
        assertPasses(filter);
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"OPTIONS,/user/login", "TRACE,/user/login", "GET,/api/pay/notify", "HEAD,/api/pay/notify", "POST,/api/pay/notify"})
    void preflightTraceAndPaymentCallbackPassWithoutCsrf(String method, String path) throws Exception {
        request.setMethod(method);
        request.setContextPath("/java");
        request.setRequestURI("/java" + path);
        assertPasses(filter);
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void trustedBrowserOriginWithMatchingTokenPassesBehindProxy(String method) throws Exception {
        request.setMethod(method);
        request.setServerName("127.0.0.1");
        request.setServerPort(9091);
        request.addHeader("Origin", "http://localhost:5173");
        addTokens("matching", "matching");
        assertPasses(filter);
    }

    @Test
    void refererIdentifiesTheOriginWhenOriginHeaderIsAbsent() throws Exception {
        request.addHeader("Referer", "https://Example.com:443/account/login?next=/");
        addTokens("matching", "matching");
        assertPasses(filter);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "", "https://other.example", "http://localhost:5174", "http://localhost:99999",
            "https://user@example.com", "https://example.com/path", "https://example.com?q", "https://example.com:",
            "bad uri", "//example.com", "http://localhost:5173/"})
    void invalidOriginNeverFallsBackToTrustedReferer(String origin) throws Exception {
        request.addHeader("Origin", origin);
        request.addHeader("Referer", "https://example.com/page");
        addTokens("matching", "matching");
        assertRejected(filter, "Invalid request origin");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "/relative", "https://other.example/page"})
    void missingOrUntrustedRefererCannotAuthorizeWrite(String referer) throws Exception {
        if (referer != null) request.addHeader("Referer", referer);
        addTokens("matching", "matching");
        assertRejected(filter, "Invalid request origin");
    }

    @ParameterizedTest
    @CsvSource({",token", "token,", "token,other", "' ',' '"})
    void bothTokensMustBePresentAndMatch(String cookieToken, String headerToken) throws Exception {
        request.addHeader("Origin", "capacitor://localhost");
        addTokens(cookieToken, headerToken);
        assertRejected(filter, "Invalid or missing CSRF token");
    }

    @Test
    void bearerOnlyCanWriteWithCompatibilityEnabled() throws Exception {
        request.addHeader("Authorization", "bEaReR credential");
        assertPasses(new CsrfProtectionFilter(cookies, origins, true));
    }

    @Test
    void bearerOnlyNeedsCsrfByDefault() throws Exception {
        request.addHeader("Authorization", "Bearer credential");
        assertRejected(filter, "Invalid request origin");
    }

    @ParameterizedTest
    @CsvSource({"access_token,session", "refresh_token,session", "access_token,''", "refresh_token,''"})
    void bearerWithEitherAuthCookieStillNeedsCsrf(String cookieName, String value) throws Exception {
        request.addHeader("Authorization", "Bearer credential");
        request.addHeader("Origin", "http://localhost");
        request.setCookies(new Cookie(cookieName, value));
        assertRejected(new CsrfProtectionFilter(cookies, origins, true), "Invalid or missing CSRF token");
    }

    @ParameterizedTest
    @CsvSource({"HTTPS://Example.com:443,200", "https://other.example,403", "null,403", "http://localhost:5173/,403"})
    void registeredCorsAndCsrfFiltersAgreeOnOriginsAndErrors(String origin, int status) throws Exception {
        request.addHeader("Origin", origin);
        addTokens("matching", "matching");
        verifyRegisteredFilters(origin, status);
    }

    @ParameterizedTest
    @CsvSource({",200", "https://other.example,403"})
    void paymentCallbackIsCsrfExemptAndSubjectToCors(String origin, int status) throws Exception {
        request.setRequestURI("/api/pay/notify");
        if (origin != null) request.addHeader("Origin", origin);
        verifyRegisteredFilters(origin, status);
    }

    private void verifyRegisteredFilters(String origin, int status) throws Exception {
        WebConfig web = new WebConfig(null, null, mock(JwtAuthenticationFilter.class), filter, origins);
        assertThat(web.corsFilter().getOrder()).isLessThan(web.csrfFilter().getOrder());
        assertThat(web.csrfFilter().getOrder()).isLessThan(web.jwtFilter().getOrder());
        web.corsFilter().getFilter().doFilter(request, response, (req, res) -> {
            assertThat(status).as("Only CORS-approved requests reach CSRF").isEqualTo(200);
            web.csrfFilter().getFilter().doFilter(req, res, chain);
        });
        assertThat(response.getStatus()).isEqualTo(status);
        if (status == 200) {
            assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo(origin);
            assertThat(chain.getRequest()).isSameAs(request);
        } else {
            assertForbiddenBody("Invalid request origin");
        }
    }

    private void addTokens(String cookie, String header) {
        if (cookie != null) request.setCookies(new Cookie("XSRF-TOKEN", cookie));
        if (header != null) request.addHeader(CookieUtil.CSRF_HEADER_NAME, header);
    }

    private void assertPasses(CsrfProtectionFilter candidate) throws Exception {
        candidate.doFilter(request, response, chain);
        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private void assertRejected(CsrfProtectionFilter candidate, String message) throws Exception {
        candidate.doFilter(request, response, chain);
        assertForbiddenBody(message);
    }

    private void assertForbiddenBody(String message) throws Exception {
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/json");
        var body = new ObjectMapper().readTree(response.getContentAsByteArray());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.required("code").textValue()).isEqualTo("403");
        assertThat(body.required("msg").textValue()).isEqualTo(message);
        assertThat(body.required("message").textValue()).isEqualTo(message);
        assertThat(body.required("data").isNull()).isTrue();
    }
}

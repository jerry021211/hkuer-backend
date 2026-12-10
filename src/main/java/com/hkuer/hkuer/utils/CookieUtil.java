package com.hkuer.hkuer.utils;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.util.Base64;

/** Applies the configured cookie policy to authentication credentials and CSRF tokens. */
@Component
public class CookieUtil {
    public static final String CSRF_HEADER_NAME = "X-XSRF-TOKEN";
    private static final SecureRandom RANDOM = new SecureRandom();

    @Value("${jwt.cookie.access-name:access_token}")
    private String ACCESS_TOKEN_COOKIE = "access_token";
    @Value("${jwt.cookie.refresh-name:refresh_token}")
    private String REFRESH_TOKEN_COOKIE = "refresh_token";
    @Value("${jwt.cookie.csrf-name:XSRF-TOKEN}")
    private String csrfTokenCookie = "XSRF-TOKEN";
    @Value("${jwt.refresh-expiration:604800000}")
    private long refreshExpirationMs = 604800000L;
    
    @Value("${jwt.cookie.refresh-path:/java/user}")
    private String refreshPath = "/java/user";

    @Value("${jwt.cookie.domain:}")
    private String cookieDomain;
    
    @Value("${jwt.cookie.secure:false}")
    private boolean cookieSecure;
    
    @Value("${jwt.cookie.same-site:Lax}")
    private String cookieSameSite;

    /** The script-readable CSRF cookie must have its own name. */
    @PostConstruct
    void validateCookieNames() {
        if (!StringUtils.hasText(csrfTokenCookie) || csrfTokenCookie.equals(ACCESS_TOKEN_COOKIE)
                || csrfTokenCookie.equals(REFRESH_TOKEN_COOKIE)) {
            throw new IllegalStateException("jwt.cookie.csrf-name must be non-blank and distinct from the auth cookie names");
        }
        // Fail fast at startup if the configured cookie name contains illegal RFC 6265 characters.
        ResponseCookie.from(csrfTokenCookie, "v").build();
    }

    /**
     * Writes the site-wide access cookie.
     */
    public void setAccessTokenCookie(HttpServletResponse response, String token, int maxAge) {
        ResponseCookie cookie = createResponseCookie(ACCESS_TOKEN_COOKIE, token, maxAge, "/", true);
        response.addHeader("Set-Cookie", cookie.toString());
    }

    /**
     * Limits refresh credentials to the configured user routes.
     */
    public void setRefreshTokenCookie(HttpServletResponse response, String token, int maxAge) {
        ResponseCookie cookie = createResponseCookie(REFRESH_TOKEN_COOKIE, token, maxAge, refreshCookiePath(), true);
        response.addHeader("Set-Cookie", cookie.toString());
    }

    /**
     * 从请求中获取Access Token
     */
    public String getAccessTokenFromCookie(HttpServletRequest request) {
        return getCookieValue(request, ACCESS_TOKEN_COOKIE);
    }

    /**
     * 从请求中获取Refresh Token
     */
    public String getRefreshTokenFromCookie(HttpServletRequest request) {
        return getCookieValue(request, REFRESH_TOKEN_COOKIE);
    }

    public String generateCsrfToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Browser scripts copy this cookie into the double-submit header. */
    public void setCsrfTokenCookie(HttpServletResponse response, String token) {
        long maxAge = Math.max(1L, refreshExpirationMs / 1000);
        response.addHeader("Set-Cookie", createResponseCookie(csrfTokenCookie, token, maxAge, "/", false).toString());
    }

    public String issueCsrfTokenCookie(HttpServletResponse response) {
        String token = generateCsrfToken();
        setCsrfTokenCookie(response, token);
        return token;
    }

    public String getCsrfTokenFromCookie(HttpServletRequest request) {
        return getCookieValue(request, csrfTokenCookie);
    }

    public boolean hasAuthCookies(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return false;
        for (Cookie cookie : cookies) {
            if (ACCESS_TOKEN_COOKIE.equals(cookie.getName()) || REFRESH_TOKEN_COOKIE.equals(cookie.getName())) return true;
        }
        return false;
    }

    public boolean hasBearerAuthorization(HttpServletRequest request) {
        return StringUtils.hasText(bearerToken(request));
    }

    /** Cookies take precedence even when bearer compatibility is enabled. */
    public String getAccessToken(HttpServletRequest request, boolean allowBearerHeader) {
        String token = getAccessTokenFromCookie(request);
        if (StringUtils.hasText(token) || !allowBearerHeader) return token;
        return bearerToken(request);
    }

    private String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        return header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7) : null;
    }

    /** Also expire the original root-scoped refresh cookie during migration. */
    public void clearTokenCookies(HttpServletResponse response) {
        setAccessTokenCookie(response, "", 0);
        setRefreshTokenCookie(response, "", 0);
        if (!"/".equals(refreshCookiePath())) {
            response.addHeader("Set-Cookie", createResponseCookie(REFRESH_TOKEN_COOKIE, "", 0, "/", true).toString());
        }
    }

    private String refreshCookiePath() {
        return StringUtils.hasText(refreshPath) ? refreshPath.trim() : "/";
    }

    private ResponseCookie createResponseCookie(String name, String value, long maxAge, String path, boolean httpOnly) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(name, value)
                .httpOnly(httpOnly)
                .path(path)
                .maxAge(maxAge)
                .secure(cookieSecure);
        
        // An empty domain leaves the cookie host-only.
        if (cookieDomain != null && !cookieDomain.trim().isEmpty()) {
            builder.domain(cookieDomain);
        }
        
        // Normalize the configured SameSite policy.
        if ("Strict".equalsIgnoreCase(cookieSameSite)) {
            builder.sameSite("Strict");
        } else if ("None".equalsIgnoreCase(cookieSameSite)) {
            builder.sameSite("None");
        } else {
            builder.sameSite("Lax");
        }
        
        return builder.build();
    }

    /**
     * 从请求中获取指定名称的Cookie值
     */
    private String getCookieValue(HttpServletRequest request, String cookieName) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookieName.equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }
}

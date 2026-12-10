package com.hkuer.hkuer.utils;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Builds HttpOnly authentication cookies and resolves credentials from incoming requests. */
@Component
public class CookieUtil {

    @Value("${jwt.cookie.access-name:access_token}")
    private String ACCESS_TOKEN_COOKIE = "access_token";
    @Value("${jwt.cookie.refresh-name:refresh_token}")
    private String REFRESH_TOKEN_COOKIE = "refresh_token";
    
    @Value("${jwt.cookie.refresh-path:/java/user}")
    private String refreshPath = "/java/user";

    @Value("${jwt.cookie.domain:}")
    private String cookieDomain;
    
    @Value("${jwt.cookie.secure:false}")
    private boolean cookieSecure;
    
    @Value("${jwt.cookie.same-site:Lax}")
    private String cookieSameSite;

    /**
     * Writes the site-wide access cookie.
     */
    public void setAccessTokenCookie(HttpServletResponse response, String token, int maxAge) {
        ResponseCookie cookie = createResponseCookie(ACCESS_TOKEN_COOKIE, token, maxAge, "/");
        response.addHeader("Set-Cookie", cookie.toString());
    }

    /**
     * Limits refresh credentials to the configured user routes.
     */
    public void setRefreshTokenCookie(HttpServletResponse response, String token, int maxAge) {
        ResponseCookie cookie = createResponseCookie(REFRESH_TOKEN_COOKIE, token, maxAge, refreshCookiePath());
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

    /** Cookies take precedence even when bearer compatibility is enabled. */
    public String getAccessToken(HttpServletRequest request, boolean allowBearerHeader) {
        String token = getAccessTokenFromCookie(request);
        if (StringUtils.hasText(token) || !allowBearerHeader) return token;
        String header = request.getHeader("Authorization");
        return header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7) : null;
    }

    /** Also expire the original root-scoped refresh cookie during migration. */
    public void clearTokenCookies(HttpServletResponse response) {
        setAccessTokenCookie(response, "", 0);
        setRefreshTokenCookie(response, "", 0);
        if (!"/".equals(refreshCookiePath())) {
            response.addHeader("Set-Cookie", createResponseCookie(REFRESH_TOKEN_COOKIE, "", 0, "/").toString());
        }
    }

    private String refreshCookiePath() {
        return StringUtils.hasText(refreshPath) ? refreshPath.trim() : "/";
    }

    private ResponseCookie createResponseCookie(String name, String value, int maxAge, String path) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(name, value)
                .httpOnly(true)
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

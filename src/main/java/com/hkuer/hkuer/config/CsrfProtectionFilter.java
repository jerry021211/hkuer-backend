package com.hkuer.hkuer.config;

import com.hkuer.hkuer.utils.CookieUtil;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Requires a trusted browser origin and a double-submit token before cookie-authenticated writes. */
@Component
public class CsrfProtectionFilter extends OncePerRequestFilter {
    public static final String CSRF_TOKEN_ATTRIBUTE = CsrfProtectionFilter.class.getName() + ".CSRF_TOKEN";
    static final String INVALID_ORIGIN = "Invalid request origin";

    private final CookieUtil cookies;
    private final AllowedOriginSupport origins;
    private final boolean allowBearerHeader;

    public CsrfProtectionFilter(CookieUtil cookies, AllowedOriginSupport origins,
                                @Value("${jwt.allow-bearer-header:false}") boolean allowBearerHeader) {
        this.cookies = cookies;
        this.origins = origins;
        this.allowBearerHeader = allowBearerHeader;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestPath = request.getRequestURI().substring(request.getContextPath().length());
        String method = request.getMethod();
        if ("OPTIONS".equals(method) || "TRACE".equals(method)) {
            chain.doFilter(request, response);
            return;
        }
        String origin = request.getHeader("Origin");
        // Validate any explicitly sent Origin before Spring's same-origin CORS shortcut or callback exemption.
        if (origin != null && !origins.isOriginAllowed(origin)) {
            reject(new ServletServerHttpResponse(response), INVALID_ORIGIN);
            return;
        }
        if ("/api/pay/notify".equals(requestPath)) {
            chain.doFilter(request, response);
            return;
        }
        if ("GET".equals(method) || "HEAD".equals(method)) {
            if (!StringUtils.hasText(cookies.getCsrfTokenFromCookie(request))) {
                response.setHeader("Cache-Control", "no-store");
                request.setAttribute(CSRF_TOKEN_ATTRIBUTE, cookies.issueCsrfTokenCookie(response));
            }
        } else if (!(allowBearerHeader && cookies.hasBearerAuthorization(request) && !cookies.hasAuthCookies(request))) {
            boolean allowed = origin != null || origins.isRefererAllowed(request.getHeader("Referer"));
            if (!allowed) {
                reject(new ServletServerHttpResponse(response), INVALID_ORIGIN);
                return;
            }
            String cookie = cookies.getCsrfTokenFromCookie(request);
            String header = request.getHeader(CookieUtil.CSRF_HEADER_NAME);
            if (!StringUtils.hasText(cookie) || !StringUtils.hasText(header)
                    || !MessageDigest.isEqual(cookie.getBytes(StandardCharsets.UTF_8), header.getBytes(StandardCharsets.UTF_8))) {
                reject(new ServletServerHttpResponse(response), "Invalid or missing CSRF token");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** CORS can reject an origin before this filter runs. Both paths use the same API envelope. */
    static void reject(ServerHttpResponse response, String message) throws IOException {
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String json = "{\"code\":\"403\",\"msg\":\"" + message + "\",\"message\":\"" + message + "\",\"data\":null}";
        response.getBody().write(json.getBytes(StandardCharsets.UTF_8));
        response.flush();
    }
}

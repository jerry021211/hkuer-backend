package com.hkuer.hkuer.config;

import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.service.userface.AuthSessionService.AccessStatus;
import com.hkuer.hkuer.service.userface.OnlineService;
import com.hkuer.hkuer.utils.CookieUtil;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.UserContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.web.util.UriUtils;

/** Establishes request identity only from a verified, active access session. */
@Component
@Slf4j
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    public static final String BAN_CHECKED_ATTRIBUTE = "hkuer.auth.banChecked";

    private final JwtUtil jwtUtil;
    private final CookieUtil cookieUtil;
    private final OnlineService onlineService;
    private final UserMapper userMapper;

    @Value("${jwt.allow-bearer-header:false}")
    private boolean allowBearerHeader;

    @Value("${jwt.debug-token-info-enabled:false}")
    private boolean debugTokenInfoEnabled;

    // 白名单路径（不需要Token验证）
    private static final String[] WHITELIST_PATHS = {
            "/mesh/public/password/code",
            "/mesh/public/password/reset",
            "/user/public-key",
            "/user/csrf",
            "/user/insert",
            "/user/login",
            "/user/refresh",
            "/user/logout", // 退出登录不需要token（允许未登录用户清除cookie）
            "/user/send-verification-code", // 发送验证码（注册时不需要登录）
            "/user/sendverificationcode", // 发送验证码（兼容不同路径格式）
            "/online/count", // 获取在线人数（无需登录）
            "/api/pay/notify", // 支付回调接口（第三方平台回调，无法携带Token）
            "/file/upload" // 上传图片接口（注册时上传头像等，允许未登录访问）
    };

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        try {
            // 跳过 CORS 预检请求 (OPTIONS)，避免预检被当成普通请求拦截返回 401
            // 实际的跨域响应头由 CorsFilter 处理
            if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                chain.doFilter(request, response);
                return;
            }

            String requestPath = normalizeRequestPath(request);
            if (requestPath == null) {
                writeError(response, 400, "非法请求路径");
                return;
            }
            // Hide the disabled route even from callers without a session.
            if ("GET".equals(request.getMethod()) && "/user/token-info".equals(requestPath) && !debugTokenInfoEnabled) {
                writeError(response, 404, "Not Found");
                return;
            }
            boolean isWhitelist = isWhitelistPath(requestPath)
                    || ("GET".equals(request.getMethod()) && (requestPath.startsWith("/mesh/public/") || requestPath.startsWith("/media/")));

            JwtUtil.AccessVerification auth = jwtUtil.verifyAccessSession(cookieUtil.getAccessToken(request, allowBearerHeader));
            if (auth.status() == AccessStatus.BANNED) {
                UserContext.clear();
                writeError(response, 403, "BANNED", "账号已被封禁，请联系管理员");
                return;
            }
            if (auth.status() != AccessStatus.OK) {
                UserContext.clear();
                if (!isWhitelist) {
                    writeError(response, 401, "未登录或Token无效");
                    return;
                }
            } else {
                String userId = auth.claims().getSubject();
                UserContext.setCurrentUserId(userId);
                request.setAttribute(BAN_CHECKED_ATTRIBUTE, Boolean.TRUE);
                onlineService.heartbeat(userId);
                if (isAdminPath(requestPath) && !isAdmin(userId)) {
                    writeError(response, 403, "权限不足，仅管理员可访问");
                    return;
                }
            }

            chain.doFilter(request, response);
        } finally {
            UserContext.clear();
        }
    }

    /**
     * 检查是否为白名单路径
     */
    private boolean isWhitelistPath(String path) {
        for (String whitelist : WHITELIST_PATHS) {
            if (path.equals(whitelist)) {
                return true;
            }
        }
        return false;
    }

    private String normalizeRequestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        String raw = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) ? uri.substring(ctx.length()) : uri;
        String decoded;
        try {
            decoded = UriUtils.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
        StringBuilder normalized = new StringBuilder(decoded.length());
        for (String segment : decoded.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) continue;
            if ("..".equals(segment)) return null;
            int semi = segment.indexOf(';');
            String clean = semi >= 0 ? segment.substring(0, semi) : segment;
            if (clean.isEmpty()) continue;
            normalized.append('/').append(clean);
        }
        return normalized.length() == 0 ? "/" : normalized.toString();
    }

    /**
     * 检查是否为管理员接口路径（以 /console 开头）
     */
    private boolean isAdminPath(String path) {
        return path != null && ("/console".equals(path) || path.startsWith("/console/"));
    }

    /**
     * 检查用户是否为管理员（usertype = 1）
     */
    private boolean isAdmin(String userId) {
        if (userId == null) {
            return false;
        }
        try {
            User user = userMapper.selectById(userId);
            return user != null && user.getUsertype() != null && user.getUsertype() == 1;
        } catch (Exception e) {
            log.error("查询用户权限失败，userId: {}", userId, e);
            return false;
        }
    }

    /** Keep the legacy message field alongside the controller envelope's msg field. */
    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        writeError(response, status, Integer.toString(status), message);
    }

    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"msg\":\"" + message
                + "\",\"message\":\"" + message + "\",\"data\":null}");
    }
}

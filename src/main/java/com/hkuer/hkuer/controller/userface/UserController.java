package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.ratelimit.RateLimit;
import com.hkuer.hkuer.config.CsrfProtectionFilter;
import com.hkuer.hkuer.entity.DTO.LoginRequest;
import com.hkuer.hkuer.entity.DTO.LoginResponse;
import com.hkuer.hkuer.entity.DTO.SendVerificationCodeRequest;
import com.hkuer.hkuer.entity.DTO.UpdateProfileRequest;
import com.hkuer.hkuer.entity.DTO.UserInsertRequest;
import com.hkuer.hkuer.entity.VO.UserMetaResponse;
import com.hkuer.hkuer.entity.VO.ProfileResponse;
import com.hkuer.hkuer.entity.VO.UserTypeResponse;
import io.jsonwebtoken.Claims;
import org.springframework.util.StringUtils;
import com.hkuer.hkuer.service.userface.UserService;
import com.hkuer.hkuer.utils.CookieUtil;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/user")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final CookieUtil cookieUtil;
    private final JwtUtil jwtUtil;
    @Value("${jwt.expiration:900000}")
    private long accessTokenExpiration;
    @Value("${jwt.expose-tokens-in-body:false}")
    private boolean exposeTokensInBody;
    @Value("${jwt.allow-bearer-header:false}")
    private boolean allowBearerHeader;
    @Value("${jwt.debug-token-info-enabled:false}")
    private boolean debugTokenInfoEnabled;

    /**
     * 发送邮箱验证码
     */
    @PostMapping("/sendverificationcode")
    @RateLimit(key = "code:reg:ip", capacity = 5, refillTokens = 5)
    @RateLimit(key = "code:reg:email", capacity = 3, refillTokens = 3, refillPeriodSeconds = 600,
            dimension = RateLimit.Dimension.PARAM, param = "#request?.email")
    public Result sendVerificationCode(@RequestBody SendVerificationCodeRequest request) {
        if (request.getEmail() == null || request.getEmail().trim().isEmpty()) {
            return Result.error("400", "邮箱不能为空");
        }
        return userService.sendVerificationCode(request.getEmail());
    }

    @RateLimit(key = "reg:ip", capacity = 20, refillTokens = 20)
    @RateLimit(key = "reg:email", capacity = 10, refillTokens = 10, refillPeriodSeconds = 600,
            dimension = RateLimit.Dimension.PARAM, param = "#request?.email")
    @PostMapping("/insert")
    public Result insert(@RequestBody UserInsertRequest request) {
        return userService.insertUser(request);
    }

    @PostMapping("/login")
    @RateLimit(key = "login:ip", capacity = 30, refillTokens = 30)
    @RateLimit(key = "login:acct", capacity = 10, refillTokens = 10,
            dimension = RateLimit.Dimension.PARAM, param = "#request?.username")
    public Result login(@RequestBody LoginRequest request, HttpServletResponse response) {
        Result result = userService.login(request);

        if ("200".equals(result.getCode()) && result.getData() instanceof LoginResponse login) {
            writeCredentials(response, login);
            cookieUtil.issueCsrfTokenCookie(response);
        }
        return result;
    }

    /** Write both cookies before removing credentials from the public response. */
    private void writeCredentials(HttpServletResponse response, LoginResponse login) {
        cookieUtil.setAccessTokenCookie(response, login.getAccessToken(), Math.toIntExact(accessTokenExpiration / 1000));
        long remainingMs = login.getRefreshExpiresAt() - System.currentTimeMillis();
        int refreshMaxAge = Math.clamp(remainingMs / 1000, 1, Integer.MAX_VALUE);
        cookieUtil.setRefreshTokenCookie(response, login.getRefreshToken(), refreshMaxAge);
        if (!exposeTokensInBody) {
            login.setAccessToken(null);
            login.setRefreshToken(null);
            login.setTokenType(null);
        }
    }

    /** Reuses a token issued earlier in the same request by the CSRF filter. */
    @GetMapping("/csrf")
    public Result getCsrfToken(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        String token = cookieUtil.getCsrfTokenFromCookie(request);
        if (!StringUtils.hasText(token)) {
            token = (String) request.getAttribute(CsrfProtectionFilter.CSRF_TOKEN_ATTRIBUTE);
        }
        if (!StringUtils.hasText(token)) token = cookieUtil.issueCsrfTokenCookie(response);
        return Result.success(java.util.Collections.singletonMap("csrfToken", token));
    }

    @GetMapping("/public-key")
    public Result getPublicKey() {
        return userService.getPublicKey();
    }

    @PostMapping("/refresh")
    public Result refresh(@RequestBody(required = false) java.util.Map<String, String> requestBody,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        String refreshToken = cookieUtil.getRefreshTokenFromCookie(httpRequest);
        if (!StringUtils.hasText(refreshToken) && (allowBearerHeader || exposeTokensInBody) && requestBody != null) {
            refreshToken = requestBody.get("refreshToken");
        }
        if (StringUtils.hasText(refreshToken)) {
            Result result = userService.refreshToken(refreshToken);
            if ("200".equals(result.getCode()) && result.getData() instanceof LoginResponse login) {
                writeCredentials(response, login);
                return result;
            }
        }

        // Remove both current and pre-upgrade cookie paths on every rejected refresh.
        cookieUtil.clearTokenCookies(response);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        return Result.error("401", "请重新登录");
    }

    @GetMapping("/whoami_frontend")
    public Result whoamiFrontend() {
        String userId = UserContext.getCurrentUserId();
        if (userId == null || userId.trim().isEmpty()) {
            return Result.error("500", "用户id未找到");
        }
        try {
            UserMetaResponse userDetails = userService.getUserMetaData(userId);
            if (userDetails == null) {
                return Result.error("500", "用户未找到");
            }
            return Result.success(userDetails);
        } catch (Exception e) {
            return Result.error("500", "获取用户基本信息失败");
        }
    }

    @PostMapping("/logout")
    public Result logout(HttpServletRequest request, HttpServletResponse response) {
        try {
            userService.logout(cookieUtil.getAccessToken(request, allowBearerHeader), cookieUtil.getRefreshTokenFromCookie(request));
        } finally {
            cookieUtil.clearTokenCookies(response);
            cookieUtil.issueCsrfTokenCookie(response);
        }
        return Result.success("退出登录成功");
    }

    /** Returns verified token metadata only when explicitly enabled. */
    @GetMapping("/token-info")
    public Result getTokenInfo(HttpServletRequest request, HttpServletResponse response) {
        if (!debugTokenInfoEnabled) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return Result.error("404", "Not Found");
        }
        Claims claims = jwtUtil.verifyAccessToken(cookieUtil.getAccessToken(request, allowBearerHeader));
        if (claims == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return Result.error("401", "请重新登录");
        }
        String userId = claims.getSubject();
        java.util.Date expiration = claims.getExpiration();
        java.util.Date issuedAt = claims.getIssuedAt();

        // Expiration is required by the access-token verifier.
        long remainingTime = expiration.getTime() - System.currentTimeMillis();
        boolean isExpired = remainingTime <= 0;

        // Only diagnostic metadata is exposed.
        java.util.Map<String, Object> tokenInfo = new java.util.HashMap<>();
        tokenInfo.put("isValid", true);
        tokenInfo.put("isExpired", isExpired);
        tokenInfo.put("userId", userId);
        tokenInfo.put("issuedAt", issuedAt != null ? issuedAt.toString() : null);
        tokenInfo.put("expiration", expiration != null ? expiration.toString() : null);
        tokenInfo.put("remainingTimeMs", remainingTime);
        tokenInfo.put("remainingTimeMinutes", remainingTime > 0 ? remainingTime / 60000.0 : 0);

        return Result.success(tokenInfo);
    }

    /**
     * 前端获取当前用户的 usertype
     */
    @GetMapping("/get_usertype")
    public Result getCurrentUserType() {
        String userId = UserContext.getCurrentUserId();
        if (userId == null || userId.trim().isEmpty()) {
            return Result.error("401", "未登录");
        }

        try {
            UserTypeResponse userType = userService.getUserType(userId);
            if (userType == null) {
                return Result.error("404", "用户不存在");
            }
            return Result.success(userType);
        } catch (Exception e) {
            return Result.error("500", "获取用户类型失败");
        }
    }

    /**
     * 获取当前登录用户的资料（昵称和头像）
     */
    @GetMapping("/profile")
    public Result getProfile() {
        String userId = UserContext.getCurrentUserId();
        if (userId == null || userId.trim().isEmpty()) {
            return Result.error("401", "未登录");
        }

        try {
            ProfileResponse profile = userService.getProfile(userId);
            if (profile == null) {
                return Result.error("404", "用户不存在");
            }
            return Result.success(profile);
        } catch (Exception e) {
            return Result.error("500", "获取用户资料失败");
        }
    }

    /**
     * 更新当前登录用户的资料（昵称和头像）
     */
    @PostMapping("/profile/update")
    public Result updateProfile(@RequestBody UpdateProfileRequest request) {
        String userId = UserContext.getCurrentUserId();
        if (userId == null || userId.trim().isEmpty()) {
            return Result.error("401", "未登录");
        }

        // 参数校验：至少提供一个字段
        if ((request.getNickname() == null || request.getNickname().trim().isEmpty())
                && (request.getAvatar() == null || request.getAvatar().trim().isEmpty())) {
            return Result.error("400", "至少需要提供一个更新字段（昵称或头像）");
        }

        return userService.updateProfile(userId, request);
    }

}

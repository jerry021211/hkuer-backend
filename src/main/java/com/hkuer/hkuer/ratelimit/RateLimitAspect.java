package com.hkuer.hkuer.ratelimit;

import com.hkuer.hkuer.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

@Aspect
@Component
@RequiredArgsConstructor
public class RateLimitAspect {
    private final RedisRateLimiter limiter;
    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final DefaultParameterNameDiscoverer names = new DefaultParameterNameDiscoverer();
    private final ConcurrentHashMap<String, Expression> expressions = new ConcurrentHashMap<>();

    @Value("${rate-limit.trust-proxy:false}")
    private boolean trustProxy;

    @Before("@annotation(com.hkuer.hkuer.ratelimit.RateLimit) || @annotation(com.hkuer.hkuer.ratelimit.RateLimits)")
    public void check(JoinPoint point) throws NoSuchAlgorithmException {
        Method method = AopUtils.getMostSpecificMethod(((MethodSignature) point.getSignature()).getMethod(),
                point.getTarget().getClass());
        var context = new MethodBasedEvaluationContext(point.getTarget(), method, point.getArgs(), names);
        for (RateLimit rule : method.getAnnotationsByType(RateLimit.class)) {
            if (!rule.condition().isBlank() && !Boolean.TRUE.equals(expression(rule.condition()).getValue(context, Boolean.class)))
                continue;
            String scope = switch (rule.dimension()) {
                case IP -> "ip:" + clientIp();
                case USER -> {
                    String user = UserContext.getCurrentUserId();
                    yield StringUtils.hasText(user) ? user : "ip:" + clientIp();
                }
                case PARAM -> {
                    String value = expression(rule.param()).getValue(context, String.class);
                    if (!StringUtils.hasText(value)) yield null;
                    byte[] bytes = value.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                    yield HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes), 0, 8);
                }
            };
            if (scope == null) continue;
            var decision = limiter.acquire(rule.key(), scope, rule.capacity(), rule.refillTokens(), rule.refillPeriodSeconds());
            if (!decision.allowed()) {
                throw new RateLimitException(Math.max(1L, (decision.retryAfterMs() + 999) / 1000), rule.message());
            }
        }
    }

    private Expression expression(String source) {
        return expressions.computeIfAbsent(source, parser::parseExpression);
    }

    private String clientIp() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return "unknown";
        HttpServletRequest request = attributes.getRequest();
        if (trustProxy) {
            String realIp = request.getHeader("X-Real-IP");
            if (StringUtils.hasText(realIp)) return realIp.trim();
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null) {
                String[] parts = forwarded.split(",");
                for (int i = parts.length - 1; i >= 0; i--) {
                    if (!parts[i].isBlank()) return parts[i].trim();
                }
            }
        }
        return request.getRemoteAddr();
    }
}

package com.hkuer.hkuer.ratelimit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisRateLimiter {
    public record Decision(boolean allowed, long remaining, long retryAfterMs) {}

    private static final DefaultRedisScript<List> BUCKET = new DefaultRedisScript<>("""
            redis.replicate_commands()
            local capacity, refill, period = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local elapsed = math.max(0, now - (tonumber(state[2]) or now))
            local tokens = math.min(capacity, (tonumber(state[1]) or capacity) + elapsed * refill / period)
            local allowed, retry = 0, 0
            if tokens >= 1 then
                allowed = 1
                tokens = tokens - 1
            else
                retry = math.ceil((1 - tokens) * period / refill)
            end
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', now)
            redis.call('PEXPIRE', KEYS[1], math.max(period * 2, 1000))
            return {allowed, math.floor(tokens), retry}
            """, List.class);

    private static final Decision BYPASS = new Decision(true, -1, 0);
    private final StringRedisTemplate redis;

    @Value("${rate-limit.enabled:true}")
    private boolean enabled = true;

    public Decision acquire(String ruleKey, String scopeKey, int capacity, int refillTokens, long refillPeriodSeconds) {
        if (!enabled) return BYPASS;
        if (capacity <= 0 || refillTokens <= 0 || refillPeriodSeconds <= 0)
            throw new IllegalArgumentException("Token bucket parameters must be positive");
        String key = "rate:limit:" + ruleKey + ":" + scopeKey;
        long periodMs = Math.multiplyExact(refillPeriodSeconds, 1000L);
        try {
            @SuppressWarnings("unchecked")
            List<Long> result = redis.execute(BUCKET, List.of(key), Integer.toString(capacity),
                    Integer.toString(refillTokens), Long.toString(periodMs));
            return new Decision(result.get(0) == 1L, result.get(1), result.get(2));
        } catch (RuntimeException e) {
            log.warn("Redis rate limit unavailable for {}: {}", ruleKey, e.getClass().getSimpleName());
            return BYPASS;
        }
    }
}

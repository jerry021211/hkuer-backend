package com.hkuer.hkuer.ratelimit;

import com.hkuer.hkuer.config.MeshDevConfig;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisRateLimiterTest extends RedisTestSupport {
    private final RedisRateLimiter limiter = new RedisRateLimiter(redis);

    @Test
    void burstDenialAndProportionalRefill() {
        assertEquals(new RedisRateLimiter.Decision(true, 1, 0), limiter.acquire("burst", "u", 2, 2, 2));
        assertEquals(new RedisRateLimiter.Decision(true, 0, 0), limiter.acquire("burst", "u", 2, 2, 2));
        var denied = limiter.acquire("burst", "u", 2, 2, 2);
        assertFalse(denied.allowed());
        assertEquals(0, denied.remaining());
        assertThat(denied.retryAfterMs()).isBetween(1L, 1000L);
        assertThat(redis.getExpire("rate:limit:burst:u", TimeUnit.MILLISECONDS)).isBetween(1L, 4000L);
        await().atMost(Duration.ofSeconds(3)).until(() -> limiter.acquire("burst", "u", 2, 2, 2).allowed());
    }

    @Test
    void oneSharedBucketAcrossConcurrentClients() {
        var other = new RedisRateLimiter(new StringRedisTemplate(connections));
        long accepted = IntStream.range(0, 32).parallel()
                .filter(i -> (i % 2 == 0 ? limiter : other).acquire("parallel", "u", 5, 1, 60).allowed())
                .count();
        assertEquals(5, accepted);
    }

    @Test
    void serializerPrefixesTheBucketAndScopesStayIndependent() {
        var scoped = new RedisRateLimiter(new MeshDevConfig().stringRedisTemplate(connections, "mesh:test:"));
        assertTrue(scoped.acquire("login:ip", "ip:1", 1, 1, 60).allowed());
        assertFalse(scoped.acquire("login:ip", "ip:1", 1, 1, 60).allowed());
        assertTrue(scoped.acquire("login:ip", "ip:2", 1, 1, 60).allowed());
        assertTrue(redis.hasKey("mesh:test:rate:limit:login:ip:ip:1"));
        assertFalse(redis.hasKey("rate:limit:login:ip:ip:1"));
    }

    @Test
    void redisFailureAllowsRequest() {
        var broken = mock(StringRedisTemplate.class, invocation -> { throw new RedisConnectionFailureException("offline"); });
        assertTrue(new RedisRateLimiter(broken).acquire("rule", "ip:1", 1, 1, 60).allowed());
    }

    @Test
    void disabledLimiterSkipsRedis() {
        var template = mock(StringRedisTemplate.class);
        var disabled = new RedisRateLimiter(template);
        ReflectionTestUtils.setField(disabled, "enabled", false);
        assertTrue(disabled.acquire("rule", "ip:1", 1, 1, 60).allowed());
        verifyNoInteractions(template);
    }

    @Test
    void invalidBucketCannotDivideByZero() {
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire("rule", "u", 1, 0, 60));
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire("rule", "u", 1, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire("rule", "u", 0, 1, 60));
    }
}

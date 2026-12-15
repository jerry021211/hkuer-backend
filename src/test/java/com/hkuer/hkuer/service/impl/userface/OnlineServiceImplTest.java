package com.hkuer.hkuer.service.impl.userface;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class OnlineServiceImplTest {
    private final AtomicLong clock = new AtomicLong();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ZSetOperations<String,String> online = mock(ZSetOperations.class);
    private final OnlineServiceImpl service = new OnlineServiceImpl(redis, clock::get);

    OnlineServiceImplTest() {
        when(redis.opsForZSet()).thenReturn(online);
    }

    @Test
    void oneWritePerUserForSixtySeconds() {
        IntStream.range(0, 32).parallel().forEach(i -> service.heartbeat("a"));
        clock.set(Duration.ofSeconds(59).toNanos());
        service.heartbeat("a");
        service.heartbeat("b");
        verify(online).add(eq("online:users"), eq("a"), anyDouble());
        verify(online).add(eq("online:users"), eq("b"), anyDouble());
        clock.set(Duration.ofSeconds(60).toNanos());
        service.heartbeat("a");
        verify(online, times(2)).add(eq("online:users"), eq("a"), anyDouble());
    }

    @Test
    void offlineAllowsImmediateReentry() {
        service.heartbeat("a");
        service.offline("a");
        service.heartbeat("a");
        verify(online).remove("online:users", "a");
        verify(online, times(2)).add(eq("online:users"), eq("a"), anyDouble());
    }

    @Test
    void failedWriteDoesNotSilenceTheNextHeartbeat() {
        when(online.add(anyString(), anyString(), anyDouble())).thenThrow(new IllegalStateException()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> service.heartbeat("a"));
        service.heartbeat("a");
        verify(online, times(2)).add(eq("online:users"), eq("a"), anyDouble());
    }
}

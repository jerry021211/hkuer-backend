package com.hkuer.hkuer.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.cache.MultiLevelCacheService.NamespaceSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MultiLevelCacheServiceTest {
    private static final TypeReference<String> STRING = new TypeReference<>() {};
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String,String> values = mock(ValueOperations.class);
    private final MultiLevelCacheService cache = new MultiLevelCacheService(redis, new ObjectMapper());

    @BeforeEach
    void setup() {
        when(redis.opsForValue()).thenReturn(values);
        cache.register(new NamespaceSpec("test", Duration.ofSeconds(10), 50, Duration.ofSeconds(30), 5, Duration.ZERO));
    }

    @Test
    void l2HitPopulatesL1AndLocalEvictionKeepsL2() {
        when(values.get("key")).thenReturn("\"redis\"");
        for (int i=0; i<2; i++)
            assertEquals("redis", cache.getOrLoad("test","key",STRING,() -> fail("Unexpected DB read")));
        verify(values).get("key");
        cache.evictNamespaceLocal("test");
        assertEquals("redis", cache.getOrLoad("test","key",STRING,() -> fail("Unexpected DB read")));
        verify(values,times(2)).get("key");
        verifyNoMoreInteractions(values);
        verify(redis,never()).delete(anyCollection());
    }

    @Test
    void twentyConcurrentMissesUseOneLoaderAndOneRedisRead() throws Exception {
        var start = new CyclicBarrier(20);
        var calls = new AtomicInteger();
        var ready = new CountDownLatch(20);
        try (var pool = Executors.newFixedThreadPool(20)) {
            List<Future<String>> results = new ArrayList<>();
            for (int i=0; i<20; i++) results.add(pool.submit(() -> {
                start.await(5,TimeUnit.SECONDS);
                ready.countDown();
                return cache.getOrLoad("test","key",STRING,() -> {
                    calls.incrementAndGet();
                    awaitLatch(ready);
                    return "db";
                });
            }));
            for (var result : results) assertEquals("db", result.get(5,TimeUnit.SECONDS));
        }
        assertEquals(1,calls.get());
        verify(values).get("key");
        verify(values).set(eq("key"),eq("\"db\""),argThat((Duration d) -> d.toSeconds()>=30 && d.toSeconds()<=35));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5,TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void nullIsOnlyCachedLocallyUntilShortExpiry() {
        cache.register(new NamespaceSpec("detail", Duration.ofSeconds(10), 5, Duration.ofSeconds(30), 0, Duration.ofMillis(200)));
        assertNull(cache.getOrLoad("detail","missing",STRING,() -> null));
        assertNull(cache.getOrLoad("detail","missing",STRING,() -> fail("Repeated miss")));
        verify(values).get("missing");
        verifyNoMoreInteractions(values);
        await().atMost(Duration.ofSeconds(3)).until(() -> "new".equals(
                cache.getOrLoad("detail","missing",STRING,() -> "new")));
        verify(values,times(2)).get("missing");
        assertNull(cache.getOrLoad("test","other",STRING,() -> null));
        assertEquals("retry",cache.getOrLoad("test","other",STRING,() -> "retry"));
    }

    @Test
    void failedLoaderIsRetriedAndRedisErrorsDoNotPreventL1() {
        when(values.get("key")).thenThrow(new IllegalStateException("offline"));
        doThrow(new IllegalStateException("offline")).when(values).set(anyString(),anyString(),any(Duration.class));
        assertThrows(IllegalArgumentException.class, () -> cache.getOrLoad("test","key",STRING,() -> {
            throw new IllegalArgumentException("db");
        }));
        assertEquals("ok",cache.getOrLoad("test","key",STRING,() -> "ok"));
        assertEquals("ok",cache.getOrLoad("test","key",STRING,() -> fail("Expected L1")));
        verify(values,times(2)).get("key");
    }

    @Test
    void evictionWaitsForCommitAndClearsBothLevels() {
        cache.getOrLoad("test","key",STRING,() -> "old");
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            cache.evict("test",List.of("key"));
            verify(redis,never()).delete(anyCollection());
            assertEquals("old",cache.getOrLoad("test","key",STRING,() -> fail("Premature eviction")));
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        verify(redis).delete(List.of("key"));
        assertEquals("new",cache.getOrLoad("test","key",STRING,() -> "new"));
    }

    @Test
    void invalidatedInFlightLoadCannotRepopulateTheCache() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var slow = pool.submit(() -> cache.getOrLoad("test","key",STRING,() -> {
                started.countDown();
                awaitLatch(release);
                return "old";
            }));
            awaitLatch(started);
            cache.evict("test", List.of("key"));
            assertEquals("new",cache.getOrLoad("test","key",STRING,() -> "new"));
            release.countDown();
            assertEquals("old",slow.get(5,TimeUnit.SECONDS));
        }
        assertEquals("new",cache.getOrLoad("test","key",STRING,() -> fail("Expected L1")));
        verify(values,never()).set(eq("key"),eq("\"old\""),any(Duration.class));
    }
}

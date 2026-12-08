package com.hkuer.hkuer.messaging;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.DynamicTableNameInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.PO.OutboxEvent;
import com.hkuer.hkuer.mapper.userface.OutboxEventMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Opt-in concurrency regression tests against real MySQL and Redis.
 * Uses a uniquely named table in hkuer_mesh_test and uniquely named Redis DB 3 keys.
 * Does not start Spring scheduling, HTTP endpoints, cloud providers, or RabbitMQ.
 * Run: mvn -o -Dtest=OutboxConcurrencyStressTest -Doutbox.stress=true test
 */
@EnabledIfSystemProperty(named = "outbox.stress", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 180)
class OutboxConcurrencyStressTest {
    private final String runId = UUID.randomUUID().toString().replace("-", "");
    private final String table = "outbox_stress_" + runId;
    private final Set<String> keys = ConcurrentHashMap.newKeySet();
    private final List<Map<String, Object>> results = new ArrayList<>();
    private final List<InteractionOutboxService> services = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private HikariDataSource dataSource;
    private JdbcTemplate jdbc;
    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redis;
    private OutboxEventMapper mapper;
    private InteractionCacheService cache;
    private ch.qos.logback.classic.Level previousLogLevel;

    @BeforeAll
    void connectToIsolatedTestResources() throws Exception {
        Properties properties = new Properties();
        Path configPath = Path.of(System.getProperty("outbox.config",
                "../../.local/mesh/application-local.properties"));
        try (Reader reader = Files.newBufferedReader(configPath)) {
            properties.load(reader);
        }
        HikariConfig pool = new HikariConfig();
        // Deliberately fixed to loopback + the documented test database.
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/hkuer_mesh_test"
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai");
        pool.setUsername(properties.getProperty("spring.datasource.username"));
        pool.setPassword(properties.getProperty("spring.datasource.password"));
        pool.setMaximumPoolSize(10); // Same as application.yml.
        pool.setConnectionTimeout(10000);
        dataSource = new HikariDataSource(pool);
        jdbc = new JdbcTemplate(dataSource);
        assertEquals("hkuer_mesh_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
        jdbc.execute("CREATE TABLE " + table + " LIKE outbox_event");
        int leaseColumns = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_schema=DATABASE() AND table_name=? AND column_name='claim_token'", Integer.class, table);
        if (leaseColumns == 0) {
            String migration = Files.readString(Path.of("src/main/resources/db/mesh/V013__outbox_claim_lease.sql"));
            jdbc.execute(migration.replace("outbox_event", table));
        }

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(OutboxEventMapper.class);
        MybatisPlusInterceptor plugins = new MybatisPlusInterceptor();
        plugins.addInnerInterceptor(new DynamicTableNameInnerInterceptor((sql, name) -> {
            if (!"outbox_event".equals(name)) throw new IllegalStateException("Unexpected table: " + name);
            return table;
        }));
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        factory.setPlugins(plugins);
        mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()))
                .getMapper(OutboxEventMapper.class);

        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration("127.0.0.1", 6379);
        redisConfig.setDatabase(3);
        String password = properties.getProperty("spring.data.redis.password", "");
        if (!password.isBlank()) redisConfig.setPassword(RedisPassword.of(password));
        redisFactory = new LettuceConnectionFactory(redisConfig);
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        redis = new StringRedisTemplate(redisFactory);
        cache = new InteractionCacheService(redis, null, null, null, null);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(InteractionOutboxService.class);
        previousLogLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.ERROR);
    }

    @BeforeEach
    void clearOnlyThisRunsRows() {
        jdbc.update("DELETE FROM " + table);
    }

    @AfterEach
    void stopTestWorkers() {
        services.forEach(InteractionOutboxService::stopWorkers);
        services.clear();
    }

    @AfterAll
    void saveResultsAndRemoveOnlyThisRunsResources() throws Exception {
        try {
            Path report = Path.of("target/outbox-stress-results.json");
            Files.createDirectories(report.getParent());
            json.writerWithDefaultPrettyPrinter().writeValue(report.toFile(), Map.of(
                    "runId", runId, "mysqlPoolSize", 10, "redisDatabase", 3,
                    "mode", "real MySQL + Redis; local outbox; no RabbitMQ", "results", results));
        } finally {
            ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(InteractionOutboxService.class))
                    .setLevel(previousLogLevel);
            try {
                if (redis != null && !keys.isEmpty()) redis.delete(keys);
            } finally {
                if (redisFactory != null) redisFactory.destroy();
                try {
                    if (jdbc != null) jdbc.execute("DROP TABLE IF EXISTS " + table);
                } finally {
                    if (dataSource != null) dataSource.close();
                }
            }
        }
    }

    @Order(1)
    @ParameterizedTest
    @ValueSource(ints = {16, 64, 128, 256})
    void concurrentAppendThenDrainUsingConfiguredBatchBudgetAndFixedDelay(int writers) throws Exception {
        int count = Integer.getInteger("outbox.events", 2000);
        assertTrue(count >= 100 && count <= 100000);
        InteractionOutboxService service = service(mapper, cache);
        String actor = "stress-" + runId + "-" + writers;
        seedKeys(actor, count);
        long[] latencies = new long[count];
        long start = System.nanoTime();
        parallel(writers, count, i -> {
            long before = System.nanoTime();
            service.append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", Integer.toString(i), actor);
            latencies[i] = System.nanoTime() - before;
        });
        double appendSeconds = secondsSince(start);
        assertEquals(count, rowCount("1=1"));
        assertEquals(count, rowCount("status='NEW'"));
        Arrays.sort(latencies);
        long drainStart = System.nanoTime();
        int rounds = 0;
        while (rowCount("status='NEW'") > 0) {
            if (rounds++ > count / 100 + 2) fail("Outbox did not drain");
            service.publishPendingEvents();
            if (rowCount("status='NEW'") > 0) Thread.sleep(1000);
        }
        double drainSeconds = secondsSince(drainStart);
        assertEquals(count, rowCount("status='PUBLISHED'"));
        assertEquals(0, rowCount("retry_count<>0"));
        List<String> values = redis.opsForValue().multiGet(keyList(actor, count));
        assertNotNull(values);
        assertTrue(values.stream().allMatch(Objects::isNull), "Stale seeded cache keys remain");
        record("burst", Map.of("writers", writers, "events", count, "appendSeconds", appendSeconds,
                "appendEventsPerSecond", count / appendSeconds,
                "appendP95Ms", latencies[(int) Math.ceil(count * .95) - 1] / 1e6,
                "appendP99Ms", latencies[(int) Math.ceil(count * .99) - 1] / 1e6,
                "drainSeconds", drainSeconds, "drainEventsPerSecond", count / drainSeconds,
                "published", count, "remainingCacheKeys", 0));
    }

    @Order(2)
    @ParameterizedTest
    @ValueSource(ints = {2, 8, 32})
    void onlyOneOwnerDeliversEachEventWhenInstancesReadTheSameBatch(int publishers) throws Exception {
        String actor = "stress-" + runId + "-duplicates-" + publishers;
        seedKeys(actor, 100);
        InteractionOutboxService producer = service(mapper, cache);
        for (int i = 0; i < 100; i++) producer.append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "" + i, actor);
        CyclicBarrier readBarrier = new CyclicBarrier(publishers);
        ConcurrentHashMap<String, AtomicInteger> deliveries = new ConcurrentHashMap<>();
        InteractionCacheService countedCache = mock(InteractionCacheService.class);
        doAnswer(invocation -> {
            InteractionEventMessage event = invocation.getArgument(0);
            cache.evict(event);
            deliveries.computeIfAbsent(event.eventId(), ignored -> new AtomicInteger()).incrementAndGet();
            return null;
        }).when(countedCache).evict(any());
        List<InteractionOutboxService> instances = new ArrayList<>();
        OutboxEventMapper coordinated = coordinatedMapper(readBarrier);
        for (int i = 0; i < publishers; i++) {
            InteractionOutboxService instance = service(coordinated, countedCache);
            ReflectionTestUtils.setField(instance, "maxBatchesPerRun", 1);
            instances.add(instance);
        }
        long start = System.nanoTime();
        parallel(publishers, publishers, i -> instances.get(i).publishPendingEvents());
        int attempts = deliveries.values().stream().mapToInt(AtomicInteger::get).sum();
        assertEquals(100, rowCount("status='PUBLISHED'"));
        assertEquals(100, deliveries.size());
        assertEquals(100, attempts);
        assertTrue(deliveries.values().stream().allMatch(n -> n.get() == 1));
        record("exclusive-delivery", Map.of("publishers", publishers, "uniqueEvents", 100,
                "deliveryAttempts", attempts, "duplicateAttempts", attempts - 100,
                "seconds", secondsSince(start), "coordinatedReadOverlap", true));
    }

    @Order(3)
    @Test
    void delayedFailureCannotOverwriteNewOwnersPublishedStatus() throws Exception {
        service(mapper, cache).append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "1", "stress-" + runId);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch published = new CountDownLatch(1);
        InteractionCacheService failingCache = mock(InteractionCacheService.class);
        doAnswer(invocation -> {
            entered.countDown();
            if (!published.await(15, TimeUnit.SECONDS)) throw new AssertionError("Success did not persist");
            throw new IllegalStateException("Injected delayed Redis failure after peer published");
        }).when(failingCache).evict(any());
        InteractionOutboxService successful = service(mapper, cache);
        InteractionOutboxService failing = service(mapper, failingCache);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> stale = executor.submit(failing::publishPendingEvents);
            assertTrue(entered.await(15, TimeUnit.SECONDS));
            jdbc.update("UPDATE " + table + " SET lease_until='2000-01-01'");
            successful.publishPendingEvents();
            assertEquals(1, rowCount("status='PUBLISHED'"));
            published.countDown();
            stale.get(15, TimeUnit.SECONDS);
            assertEquals(1, rowCount("status='PUBLISHED' AND retry_count=0 AND claim_token IS NULL"));
            record("stale-failure-rejected", Map.of("publishers", 2, "finalStatus", "PUBLISHED", "retryCount", 0));
        } finally {
            published.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    @Order(4)
    @Test
    void onlyClaimOwnerFailsAndRetryCountMatchesActualAttempts() throws Exception {
        service(mapper, cache).append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "1", "stress-" + runId);
        int publishers = 32;
        InteractionCacheService failingCache = mock(InteractionCacheService.class);
        AtomicInteger failures = new AtomicInteger();
        doAnswer(invocation -> {
            failures.incrementAndGet();
            throw new IllegalStateException("Injected Redis outage");
        }).when(failingCache).evict(any());
        OutboxEventMapper coordinated = coordinatedMapper(new CyclicBarrier(publishers));
        List<InteractionOutboxService> instances = new ArrayList<>();
        for (int i = 0; i < publishers; i++) {
            InteractionOutboxService instance = service(coordinated, failingCache);
            ReflectionTestUtils.setField(instance, "maxBatchesPerRun", 1);
            instances.add(instance);
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            jdbc.update("UPDATE " + table + " SET next_retry_at='2000-01-01'");
            parallel(publishers, publishers, i -> instances.get(i).publishPendingEvents());
            assertEquals(attempt, failures.get());
            assertEquals(1, rowCount("status='NEW' AND retry_count=" + attempt));
        }
        record("accurate-retry-count", Map.of("actualFailures", failures.get(), "storedRetryCount", 3));
    }

    @Order(5)
    @Test
    void retryExhaustionUsesCooldownThenRecoversAutomatically() {
        service(mapper, cache).append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "1", "stress-" + runId);
        InteractionCacheService failingCache = mock(InteractionCacheService.class);
        doThrow(new IllegalStateException("Injected Redis outage")).when(failingCache).evict(any());
        InteractionOutboxService service = service(mapper, failingCache);
        for (int attempt = 0; attempt < 10; attempt++) {
            // Make eligibility independent of DB/JVM clock skew and millisecond rounding.
            jdbc.update("UPDATE " + table + " SET next_retry_at='2000-01-01 00:00:00'");
            service.publishPendingEvents();
            assertEquals(attempt + 1, jdbc.queryForObject("SELECT retry_count FROM " + table, Integer.class));
            long remaining = jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND,NOW(3),next_retry_at) FROM " + table, Long.class);
            long expected = attempt < 9 ? Math.min(300, 5L << Math.min(attempt, 6)) : 900;
            assertTrue(remaining >= expected - 2 && remaining <= expected, "Unexpected retry backoff: " + remaining);
        }
        assertEquals(1, rowCount("status='FAILED' AND retry_count=10"));
        service(mapper, cache).publishPendingEvents();
        assertEquals(1, rowCount("status='FAILED'"));
        jdbc.update("UPDATE " + table + " SET next_retry_at='2000-01-01'");
        service(mapper, cache).publishPendingEvents();
        assertEquals(1, rowCount("status='PUBLISHED' AND retry_count=10 AND last_error IS NULL"));
        record("retry-exhaustion-recovery", Map.of("attempts", 10, "statusAfterCooldownAndRecovery", "PUBLISHED",
                "retryDelaysAccelerated", true));
    }

    @Order(6)
    @Test
    void expiredLeaseIsRecoverableAndOldTokenCannotCompleteOrRetry() {
        service(mapper, cache).append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "1", "stress-" + runId);
        String id = mapper.selectReady(1).getFirst().getEventId();
        assertEquals(1, mapper.claim(id, "old-owner", 30));
        assertEquals(0, mapper.claim(id, "new-owner", 30));
        jdbc.update("UPDATE " + table + " SET lease_until='2000-01-01'");
        assertEquals(0, mapper.complete(id, "old-owner"));
        assertEquals(1, mapper.claim(id, "new-owner", 30));
        assertEquals(0, mapper.complete(id, "old-owner"));
        assertEquals(0, mapper.retry(id, "old-owner", "stale", 10, 900));
        assertEquals(1, rowCount("status='PROCESSING' AND claim_token='new-owner' AND retry_count=0"));
        assertEquals(1, mapper.complete(id, "new-owner"));
        record("lease-recovery-and-token-fencing", Map.of("finalStatus", "PUBLISHED"));
    }

    @Order(7)
    @Test
    void appendParticipatesInBusinessTransactionRollbackUnderConcurrency() throws Exception {
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        InteractionOutboxService service = service(mapper, cache);
        parallel(128, 1000, i -> transaction.executeWithoutResult(status -> {
            service.append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "" + i, "stress-" + runId);
            if (i % 2 == 0) status.setRollbackOnly();
        }));
        assertEquals(500, rowCount("status='NEW'"));
        assertEquals(0, rowCount("MOD(CAST(aggregate_id AS UNSIGNED),2)=0"));
        service.publishPendingEvents();
        assertEquals(500, rowCount("status='PUBLISHED'"));
        record("transaction-rollback", Map.of("writers", 128, "committed", 500, "rolledBack", 500));
    }

    @Order(8)
    @Test
    void databaseFailureAfterEvictionLeavesRecoverableLease() throws Exception {
        String actor = "stress-" + runId + "-db-failure";
        seedKeys(actor, 1);
        service(mapper, cache).append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "0", actor);
        OutboxEventMapper broken = (OutboxEventMapper) Proxy.newProxyInstance(OutboxEventMapper.class.getClassLoader(),
                new Class<?>[]{OutboxEventMapper.class}, (proxy, method, args) -> {
                    if (Set.of("complete", "retry").contains(method.getName())) throw new IllegalStateException("Injected DB failure");
                    try { return method.invoke(mapper, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
        service(broken, cache).publishPendingEvents();
        assertEquals(1, rowCount("status='PROCESSING'"));
        assertFalse(redis.hasKey(keyList(actor, 1).getFirst()));
        jdbc.update("UPDATE " + table + " SET lease_until='2000-01-01'");
        service(mapper, cache).publishPendingEvents();
        assertEquals(1, rowCount("status='PUBLISHED'"));
        record("db-failure-recovery", Map.of("finalStatus", "PUBLISHED", "idempotentRedelivery", true));
    }

    @Order(9)
    @Test
    void malformedEventDoesNotPermanentlyBlockHealthyEvents() throws Exception {
        InteractionOutboxService service = service(mapper, cache);
        for (int i = 0; i < 101; i++) service.append(InteractionEventTypes.POST_LIKE_CHANGED, "POST", "" + i, "stress-" + runId);
        jdbc.update("UPDATE " + table + " SET payload='{}',created_at='2000-01-01' WHERE aggregate_id='0'");
        service.publishPendingEvents();
        service.publishPendingEvents();
        assertEquals(100, rowCount("status='PUBLISHED'"));
        assertEquals(1, rowCount("status='NEW' AND retry_count=1"));
        record("poison-event-isolation", Map.of("healthyPublished", 100, "invalidRetryScheduled", 1));
    }

    private InteractionOutboxService service(OutboxEventMapper eventMapper, InteractionCacheService localCache) {
        InteractionOutboxService result = new InteractionOutboxService(eventMapper, json, mock(RabbitTemplate.class));
        ReflectionTestUtils.setField(result, "messagingEnabled", false);
        ReflectionTestUtils.setField(result, "localOutbox", true);
        ReflectionTestUtils.setField(result, "localCache", localCache);
        result.startWorkers();
        services.add(result);
        return result;
    }

    private OutboxEventMapper coordinatedMapper(CyclicBarrier readBarrier) {
        return (OutboxEventMapper) Proxy.newProxyInstance(OutboxEventMapper.class.getClassLoader(),
                new Class<?>[]{OutboxEventMapper.class}, (proxy, method, args) -> {
                    Object result;
                    try { result = method.invoke(mapper, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                    // Real SELECT completes first: the barrier only makes the race reproducible.
                    if (method.getName().equals("selectReady")) readBarrier.await(30, TimeUnit.SECONDS);
                    return result;
                });
    }

    private void seedKeys(String actor, int count) {
        Map<String, String> values = new HashMap<>();
        for (String key : keyList(actor, count)) {
            keys.add(key);
            values.put(key, "stale");
        }
        redis.opsForValue().multiSet(values);
        for (String key : values.keySet()) redis.expire(key, Duration.ofMinutes(15));
    }

    private List<String> keyList(String actor, int count) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < count; i++) result.add("hkuer:cache:like:state:" + actor + ":" + i);
        return result;
    }

    private int rowCount(String predicate) {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + predicate, Integer.class));
    }

    private void parallel(int threads, int count, IntConsumer action) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger next = new AtomicInteger();
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) tasks.add(executor.submit(() -> {
                try { if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("Start timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                for (int i; (i = next.getAndIncrement()) < count;) action.accept(i);
            }));
            start.countDown();
            for (Future<?> task : tasks) task.get(120, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private double secondsSince(long start) { return (System.nanoTime() - start) / 1e9; }

    private void record(String scenario, Map<String, Object> measurements) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scenario", scenario);
        result.putAll(measurements);
        results.add(result);
        System.out.println("OUTBOX_STRESS " + result);
    }
}

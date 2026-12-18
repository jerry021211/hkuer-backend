package com.hkuer.hkuer.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class MultiLevelCacheService {
    public record NamespaceSpec(String name, Duration l1Ttl, long l1MaxSize, Duration l2Ttl,
                                int l2JitterSeconds, Duration nullL1Ttl) {}
    private record Namespace(NamespaceSpec spec, Cache<String,Object> local) {}

    private static final Object NULL_SENTINEL = new Object();
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final ConcurrentHashMap<String,Namespace> namespaces = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,CompletableFuture<Object>> flights = new ConcurrentHashMap<>();

    public void register(NamespaceSpec spec) {
        namespaces.computeIfAbsent(spec.name(), name -> {
            var local = Caffeine.newBuilder().maximumSize(spec.l1MaxSize()).expireAfter(new Expiry<String,Object>() {
                @Override public long expireAfterCreate(String key, Object value, long now) {
                    return (value == NULL_SENTINEL ? spec.nullL1Ttl() : spec.l1Ttl()).toNanos();
                }
                @Override public long expireAfterUpdate(String key, Object value, long now, long remaining) {
                    return expireAfterCreate(key, value, now);
                }
                @Override public long expireAfterRead(String key, Object value, long now, long remaining) {
                    return remaining;
                }
            }).build();
            return new Namespace(spec, local);
        });
    }

    public <T> T getOrLoad(String namespace, String key, TypeReference<T> type, Supplier<T> loader) {
        return getOrLoad(namespace, key, type, loader, value -> true);
    }

    @SuppressWarnings("unchecked")
    public <T> T getOrLoad(String namespace, String key, TypeReference<T> type, Supplier<T> loader, Predicate<T> valid) {
        Namespace ns = Objects.requireNonNull(namespaces.get(namespace), namespace);
        Object hit = ns.local().getIfPresent(key);
        if (hit != null) return hit == NULL_SENTINEL ? null : (T) hit;

        String id = namespace + ":" + key;
        var flight = new CompletableFuture<Object>();
        var active = flights.putIfAbsent(id, flight);
        if (active != null) {
            try {
                T shared = (T) active.join();
                return shared != null && !valid.test(shared) ? loader.get() : shared;
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException cause) throw cause;
                throw e;
            }
        }
        try {
            hit = ns.local().getIfPresent(key);
            if (hit != null) {
                T value = hit == NULL_SENTINEL ? null : (T) hit;
                flight.complete(value);
                return value;
            }
            T value = read(key, type);
            boolean miss = value == null || !valid.test(value);
            if (miss) {
                value = loader.get();
                if (value != null && !valid.test(value)) {
                    flight.complete(value);
                    return value;
                }
            }
            synchronized (flight) {
                if (flights.get(id) == flight) {
                    if (value != null) {
                        if (miss) write(key, value, ns.spec());
                        ns.local().put(key, value);
                    } else if (ns.spec().nullL1Ttl().isPositive()) {
                        ns.local().put(key, NULL_SENTINEL);
                    }
                }
            }
            flight.complete(value);
            return value;
        } catch (RuntimeException | Error e) {
            flight.completeExceptionally(e);
            throw e;
        } finally {
            flights.remove(id, flight);
        }
    }

    private <T> T read(String key, TypeReference<T> type) {
        try {
            String raw = redis.opsForValue().get(key);
            return raw == null ? null : json.readValue(raw, type);
        } catch (RuntimeException | JsonProcessingException ignored) {
            return null;
        }
    }

    private void write(String key, Object value, NamespaceSpec spec) {
        try {
            int jitter = ThreadLocalRandom.current().nextInt(spec.l2JitterSeconds() + 1);
            redis.opsForValue().set(key, json.writeValueAsString(value), spec.l2Ttl().plusSeconds(jitter));
        } catch (RuntimeException | JsonProcessingException ignored) {}
    }

    public void evict(String namespace, Collection<String> keys) {
        var snapshot = List.copyOf(keys);
        afterCommit(() -> {
            var local = namespaces.get(namespace).local();
            try {
                redis.delete(snapshot);
            } catch (RuntimeException ignored) {}
            for (String key : snapshot) {
                String id = namespace + ":" + key;
                var flight = flights.get(id);
                if (flight != null) {
                    synchronized (flight) { flights.remove(id, flight); }
                }
            }
            local.invalidateAll(snapshot);
        });
    }

    public void evictNamespaceLocal(String namespace) {
        afterCommit(() -> {
            String prefix = namespace + ":";
            flights.forEach((id, flight) -> {
                if (id.startsWith(prefix)) {
                    synchronized (flight) { flights.remove(id, flight); }
                }
            });
            namespaces.get(namespace).local().invalidateAll();
        });
    }

    public static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else action.run();
    }
}

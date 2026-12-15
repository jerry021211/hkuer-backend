package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.VO.MeshPage;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@Service
@RequiredArgsConstructor
public class MeshFeedCacheService {
    private static final String HOME = "hkuer:cache:mesh:home";
    private static final List<String> KINDS = List.of("qa", "job", "life", "market", "rental");
    private static final Set<String> VIEWER_FIELDS = Set.of("liked","favorited","same","watching","disliked","own","locked");
    private static final TypeReference<MeshPage<Map<String,Object>>> PAGE = new TypeReference<>() {};
    private static final TypeReference<Map<String,Object>> SUMMARY = new TypeReference<>() {};
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    static boolean eligible(String kind, String keyword, String tag, String category, String author,
                            String region, Long courseId, String sort, int current, int size) {
        if (current < 1 || current > 3 || size != 20 || !"latest".equals(sort) || courseId != null) return false;
        if (kind != null && !kind.isEmpty() && !KINDS.contains(kind)) return false;
        for (String value : new String[]{keyword,tag,category,author,region})
            if (value != null && !value.isBlank()) return false;
        return true;
    }

    private static String key(String kind, int current) {
        return "hkuer:cache:mesh:feed:" + (kind == null || kind.isEmpty() ? "all" : kind) + ":p" + current + ":s20";
    }

    private <T> T read(String key, TypeReference<T> type) {
        try {
            String value = redis.opsForValue().get(key);
            return value == null ? null : json.readValue(value, type);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void write(String key, Object value) {
        try {
            redis.opsForValue().set(key, json.writeValueAsString(value),
                    Duration.ofSeconds(15 + ThreadLocalRandom.current().nextInt(4)));
        } catch (Exception ignored) {}
    }

    public Map<String,Object> getHome() { return read(HOME, SUMMARY); }
    public void putHome(Map<String,Object> home) { write(HOME, home); }

    public MeshPage<Map<String,Object>> getFeed(String kind, int current) {
        return read(key(kind,current), PAGE);
    }

    public void putFeed(String kind, MeshPage<Map<String,Object>> page) {
        for (var row : page.records())
            if (!Collections.disjoint(row.keySet(), VIEWER_FIELDS)) return;
        write(key(kind,page.current()), page);
    }

    private static void pages(List<String> keys, String kind) {
        for (int page = 1; page <= 3; page++) keys.add(key(kind,page));
    }

    public void evictKind(String kind) {
        if (kind == null || !KINDS.contains(kind)) {
            evictAll();
            return;
        }
        List<String> keys = new ArrayList<>();
        pages(keys,kind);
        pages(keys,"all");
        if ("qa".equals(kind)) keys.add(HOME);
        evict(keys);
    }

    public void evictAll() {
        List<String> keys = new ArrayList<>();
        keys.add(HOME);
        pages(keys,"all");
        KINDS.forEach(kind -> pages(keys,kind));
        evict(keys);
    }

    public void evictHome() { evict(List.of(HOME)); }

    private void evict(List<String> keys) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { delete(keys); }
            });
        } else delete(keys);
    }

    private void delete(List<String> keys) {
        try {
            redis.delete(keys);
        } catch (RuntimeException ignored) {}
    }
}

package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.core.type.TypeReference;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hkuer.hkuer.cache.MultiLevelCacheService;
import com.hkuer.hkuer.cache.MultiLevelCacheService.NamespaceSpec;
import com.hkuer.hkuer.entity.VO.MeshPage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

@Service
public class MeshCourseCacheService {
    private static final String LIST = "course:list";
    private static final String SUBJECTS = "course:subjects";
    private static final String GEN = "hkuer:cache:course:gen";
    private static final Set<Integer> SIZES = Set.of(1,10,20,24,50);
    private static final TypeReference<MeshPage<Map<String,Object>>> PAGE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String,Object>>> ROWS = new TypeReference<>() {};
    private final MultiLevelCacheService cache;
    private final StringRedisTemplate redis;
    private final Cache<String,String> generation = Caffeine.newBuilder()
            .maximumSize(1).expireAfterWrite(Duration.ofSeconds(2)).build();

    public MeshCourseCacheService(MultiLevelCacheService cache, StringRedisTemplate redis) {
        this.cache = cache;
        this.redis = redis;
        cache.register(new NamespaceSpec(LIST, Duration.ofSeconds(15), 300, Duration.ofSeconds(30), 5, Duration.ZERO));
        cache.register(new NamespaceSpec(SUBJECTS, Duration.ofSeconds(15), 50, Duration.ofSeconds(30), 5, Duration.ZERO));
    }

    public boolean eligibleList(String code, String name, String keyword, boolean mine, int current, int size) {
        return !mine && current >= 1 && current <= 3 && SIZES.contains(size)
                && !StringUtils.hasText(code) && !StringUtils.hasText(name) && !StringUtils.hasText(keyword);
    }

    private String generation() {
        try {
            return generation.get(GEN, key -> Objects.toString(redis.opsForValue().get(key), "0"));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String part(String value) {
        return URLEncoder.encode(Objects.toString(value, ""), StandardCharsets.UTF_8);
    }

    private static List<Map<String,Object>> copy(List<Map<String,Object>> rows) {
        return rows.stream().<Map<String,Object>>map(LinkedHashMap::new).toList();
    }

    public MeshPage<Map<String,Object>> getOrLoadList(String level, String subject, String sort, int current, int size,
            Supplier<MeshPage<Map<String,Object>>> loader) {
        String gen = generation();
        String key = "hkuer:cache:course:list:" + gen + ":" + part(level) + ":" + part(subject) + ":" + part(sort)
                + ":p" + current + ":s" + size;
        var page = gen == null ? loader.get() : cache.getOrLoad(LIST,key,PAGE,loader);
        return new MeshPage<>(copy(page.records()), page.total(), page.current(), page.size(), page.pages(),
                page.nextCursor(), page.hasMore());
    }

    public List<Map<String,Object>> getOrLoadSubjects(String level, Supplier<List<Map<String,Object>>> loader) {
        String gen = generation();
        String key = "hkuer:cache:course:subjects:" + gen + ":" + part(level);
        return copy(gen == null ? loader.get() : cache.getOrLoad(SUBJECTS,key,ROWS,loader));
    }

    public void evictAll() {
        MultiLevelCacheService.afterCommit(() -> {
            try {
                redis.opsForValue().increment(GEN);
            } catch (RuntimeException ignored) {}
            generation.invalidate(GEN);
        });
        cache.evictNamespaceLocal(LIST);
        cache.evictNamespaceLocal(SUBJECTS);
    }
}

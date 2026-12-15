package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.core.type.TypeReference;
import com.hkuer.hkuer.cache.MultiLevelCacheService;
import com.hkuer.hkuer.cache.MultiLevelCacheService.NamespaceSpec;
import com.hkuer.hkuer.entity.VO.MeshPage;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

@Service
public class MeshFeedCacheService {
    private static final String HOME_NS = "mesh:home";
    private static final String FEED_NS = "mesh:feed";
    private static final String DETAIL_NS = "mesh:detail";
    private static final String HOME = "hkuer:cache:mesh:home";
    private static final List<String> KINDS = List.of("qa", "job", "life", "market", "rental");
    private static final Set<String> VIEWER_FIELDS = Set.of("liked","favorited","same","watching","disliked","own","locked");
    private static final TypeReference<MeshPage<Map<String,Object>>> PAGE = new TypeReference<>() {};
    private static final TypeReference<Map<String,Object>> SUMMARY = new TypeReference<>() {};
    private final MultiLevelCacheService cache;

    public MeshFeedCacheService(MultiLevelCacheService cache) {
        this.cache = cache;
        cache.register(new NamespaceSpec(HOME_NS, Duration.ofSeconds(8), 10, Duration.ofSeconds(20), 5, Duration.ZERO));
        cache.register(new NamespaceSpec(FEED_NS, Duration.ofSeconds(6), 200, Duration.ofSeconds(15), 5, Duration.ZERO));
        cache.register(new NamespaceSpec(DETAIL_NS, Duration.ofSeconds(8), 2000, Duration.ofSeconds(20), 10, Duration.ofSeconds(3)));
    }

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

    private static String detailKey(long id) {
        return "hkuer:cache:mesh:detail:" + id;
    }

    private static boolean publicRow(Map<String,Object> row) {
        return Collections.disjoint(row.keySet(), VIEWER_FIELDS);
    }

    public Map<String,Object> getOrLoadHome(Supplier<Map<String,Object>> loader) {
        return new LinkedHashMap<>(cache.getOrLoad(HOME_NS, HOME, SUMMARY, loader));
    }

    public MeshPage<Map<String,Object>> getOrLoadFeed(String kind, int current,
            Supplier<MeshPage<Map<String,Object>>> loader) {
        var page = cache.getOrLoad(FEED_NS, key(kind,current), PAGE, loader,
                value -> value.records().stream().allMatch(MeshFeedCacheService::publicRow));
        var rows = page.records().stream().<Map<String,Object>>map(LinkedHashMap::new).toList();
        return new MeshPage<>(rows, page.total(), page.current(), page.size(), page.pages(),
                page.nextCursor(), page.hasMore());
    }

    public Map<String,Object> getOrLoadDetail(long postId, Supplier<Map<String,Object>> loader) {
        var row = cache.getOrLoad(DETAIL_NS, detailKey(postId), SUMMARY, loader,
                value -> value.get("status") instanceof Number status && status.intValue() == 1 && publicRow(value));
        return row != null && row.get("status") instanceof Number status && status.intValue() == 1
                ? new LinkedHashMap<>(row) : null;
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
        cache.evict(FEED_NS,keys);
        if ("qa".equals(kind)) evictHome();
    }

    public void evictDetail(long postId) {
        cache.evict(DETAIL_NS,List.of(detailKey(postId)));
    }

    public void evictPost(long postId, String kind) {
        evictDetail(postId);
        evictKind(kind);
    }

    public void evictAll() {
        List<String> keys = new ArrayList<>();
        pages(keys,"all");
        KINDS.forEach(kind -> pages(keys,kind));
        cache.evict(FEED_NS,keys);
        evictHome();
        cache.evictNamespaceLocal(DETAIL_NS);
    }

    public void evictHome() {
        cache.evict(HOME_NS,List.of(HOME));
    }
}

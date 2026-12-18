package com.hkuer.hkuer.service.impl.userface;

import com.hkuer.hkuer.cache.MultiLevelCacheService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class MeshUnreadCacheService {
    private static final String PREFIX = "mesh:unread:";
    private static final String TTL_SECONDS = "300";
    private static final DefaultRedisScript<Long> WRITE_SCRIPT = new DefaultRedisScript<>(
            "redis.call('HSET', KEYS[1], 'chat', ARGV[1], 'notice', ARGV[2], 'system', ARGV[3]); " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4])); return 1;",
            Long.class);
    private final StringRedisTemplate redis;

    private static Map<String,Long> counts(long chat, long notice, long system) {
        return Map.of("chat",chat,"notice",notice,"system",system,"total",chat+notice+system);
    }

    public Map<String,Long> getOrLoad(String userId, Supplier<Map<String,Long>> loader) {
        String key = PREFIX + userId;
        try {
            var fields = redis.<String,String>opsForHash().entries(key);
            if (fields.containsKey("chat") && fields.containsKey("notice") && fields.containsKey("system")) {
                return counts(Long.parseLong(fields.get("chat")),Long.parseLong(fields.get("notice")),
                        Long.parseLong(fields.get("system")));
            }
        } catch (RuntimeException ignored) {}

        var loaded = loader.get();
        long chat = loaded.get("chat"), notice = loaded.get("notice"), system = loaded.get("system");
        try {
            redis.execute(WRITE_SCRIPT, List.of(key), Long.toString(chat), Long.toString(notice),
                    Long.toString(system), TTL_SECONDS);
        } catch (RuntimeException ignored) {}
        return counts(chat,notice,system);
    }

    public void evict(String userId) {
        if (userId == null || userId.isBlank()) return;
        MultiLevelCacheService.afterCommit(() -> {
            try {
                redis.delete(PREFIX + userId);
            } catch (RuntimeException ignored) {}
        });
    }
}

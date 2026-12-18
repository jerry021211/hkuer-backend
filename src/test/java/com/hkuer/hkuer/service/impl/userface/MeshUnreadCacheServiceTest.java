package com.hkuer.hkuer.service.impl.userface;

import com.hkuer.hkuer.mapper.userface.MeshContentMapper;
import com.hkuer.hkuer.mapper.userface.MeshSocialMapper;
import com.hkuer.hkuer.service.userface.MuteService;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import com.hkuer.hkuer.utils.UserContext;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MeshUnreadCacheServiceTest {
    private static final String KEY = "mesh:unread:me";
    private static final Map<String,String> FIELDS = Map.of("chat","2","notice","3","system","4");
    private static final Map<String,Long> COUNTS = Map.of("chat",2L,"notice",3L,"system",4L,"total",9L);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final HashOperations<String,String,String> hash = mock(HashOperations.class);
    private final MeshUnreadCacheService cache = new MeshUnreadCacheService(redis);
    private final MeshSocialMapper mapper = mock(MeshSocialMapper.class);
    private final SnowflakeIdGenerator ids = mock(SnowflakeIdGenerator.class);
    private final MeshSocialServiceImpl service = new MeshSocialServiceImpl(mapper,null,null,null,null,
            mock(MuteService.class),ids,null,cache);

    @BeforeEach void setup() {
        UserContext.setCurrentUserId("me");
        when(redis.<String,String>opsForHash()).thenReturn(hash);
    }

    @AfterEach void clear() { UserContext.clear(); }

    @Test void hashHitNeedsNoQueries() {
        when(hash.entries(KEY)).thenReturn(FIELDS);
        assertEquals(COUNTS,service.unread());
        verifyNoInteractions(mapper);
        verify(hash).entries(KEY);
        verifyNoMoreInteractions(hash);
    }

    @Test void missAggregatesCountsAndStoresThreeFieldsForFiveMinutes() {
        when(mapper.unreadChatCount("me")).thenReturn(2L);
        when(mapper.unreadNotificationCounts("me")).thenReturn(Map.of(
                "systemUnread",BigDecimal.valueOf(4),"noticeUnread",BigDecimal.valueOf(3)));
        assertEquals(COUNTS,service.unread());
        verify(redis).execute(any(), eq(java.util.List.of(KEY)), eq("2"), eq("3"), eq("4"), eq("300"));
    }

    @Test void redisFailuresAndPartialHashesFallBackToLoader() {
        when(hash.entries(KEY)).thenReturn(Map.of("chat","8")).thenThrow(new IllegalStateException());
        doThrow(new IllegalStateException()).when(redis).execute(any(), anyList(), any(), any(), any(), any());
        for (int i=0; i<2; i++) {
            assertEquals(COUNTS,cache.getOrLoad("me",() -> Map.of("chat",2L,"notice",3L,"system",4L)));
        }
        when(redis.delete(KEY)).thenThrow(new IllegalStateException());
        assertDoesNotThrow(() -> cache.evict("me"));
    }

    @Test void notificationReadEvictsAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.readNotification(12);
            verify(mapper).readNotification("me",12);
            verify(redis,never()).delete(KEY);
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        verify(redis).delete(KEY);
    }

    @Test void readEvictsOnlyWhenWatermarkAdvances() {
        when(mapper.isMember(7,"me")).thenReturn(1);
        when(mapper.read(7,"me",0)).thenReturn(0,1);
        service.read(7,-1);
        verify(redis,never()).delete(KEY);
        service.read(7,0);
        verify(redis).delete(KEY);
        var config = new Configuration();
        config.addMapper(MeshSocialMapper.class);
        String sql = config.getMappedStatement(MeshSocialMapper.class.getName()+".read").getBoundSql(Map.of()).getSql();
        assertTrue(sql.contains("cm.last_read_id < t.max_id"));
        assertTrue(sql.contains("id <= ?"));
    }

    @Test void onlyNewMessagesInvalidateRecipient() {
        when(mapper.isMember(7,"me")).thenReturn(1);
        when(mapper.peerId(7,"me")).thenReturn("peer");
        when(ids.nextId()).thenReturn(99L);
        when(mapper.existingMessage("me","client-1",7)).thenReturn(null,"99");
        assertEquals("99",service.message(7,"hi","client-1"));
        assertEquals("99",service.message(7,"hi","client-1"));
        verify(mapper).message(99,7,"me","hi","client-1");
        verify(mapper).peerId(7,"me");
        verify(redis).delete("mesh:unread:peer");
        verify(redis,never()).delete(KEY);
    }

    @Test void postNotificationEvictsOnlyTheRecipient() {
        var content = mock(MeshContentMapper.class);
        when(content.detail(7,"me",true)).thenReturn(Map.of("authorId","owner","kind","qa"));
        new MeshNotificationService(content,ids,cache).post(7,"me","interaction","title","text");
        verify(redis).delete("mesh:unread:owner");
        verify(redis,never()).delete(KEY);
    }
}

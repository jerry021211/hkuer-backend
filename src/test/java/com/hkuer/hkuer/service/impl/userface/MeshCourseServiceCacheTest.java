package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.cache.MultiLevelCacheService;
import com.hkuer.hkuer.entity.VO.MeshPage;
import com.hkuer.hkuer.mapper.userface.MeshCourseMapper;
import com.hkuer.hkuer.service.userface.MuteService;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import com.hkuer.hkuer.utils.UserContext;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MeshCourseServiceCacheTest {
    private static final String GEN = "hkuer:cache:course:gen";
    private final MeshCourseMapper mapper = mock(MeshCourseMapper.class);
    private final com.hkuer.hkuer.mapper.userface.UserMapper userMapper = mock(com.hkuer.hkuer.mapper.userface.UserMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String,String> values = mock(ValueOperations.class);
    private final Map<String,String> store = new HashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private final MultiLevelCacheService levels = new MultiLevelCacheService(redis,json);
    private final MeshCourseCacheService cache = new MeshCourseCacheService(levels,redis);
    private final MeshCourseServiceImpl service = new MeshCourseServiceImpl(json,cache,null,null,mapper,
            userMapper,mock(SnowflakeIdGenerator.class),mock(MuteService.class));

    @BeforeEach void setup() {
        UserContext.clear();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(i -> store.get(i.getArgument(0)));
        doAnswer(i -> {
            store.put(i.getArgument(0),i.getArgument(1));
            Duration ttl = i.getArgument(2);
            assertTrue(ttl.toSeconds() >= 30 && ttl.toSeconds() <= 35);
            return null;
        }).when(values).set(anyString(),anyString(),any(Duration.class));
        when(values.increment(GEN)).thenAnswer(i -> {
            long next = Long.parseLong(store.getOrDefault(GEN,"0"))+1;
            store.put(GEN,Long.toString(next));
            return next;
        });
    }

    @AfterEach void clear() { UserContext.clear(); }

    private MeshPage<Map<String,Object>> page() {
        return service.list("","","","UG","COMP",false,"code",1,24);
    }

    @Test void onePublicSnapshotWithPerUserBatchFlagsIncludingAfterL2Hit() {
        List<Map<String,Object>> rows = List.of(
                Map.of("id","11","participating",false,"bookmarked",false),
                Map.of("id","12","participating",false,"bookmarked",false));
        when(mapper.list("","","","UG","COMP",false,null,"code",24,0)).thenReturn(rows);
        when(mapper.count("","","","UG","COMP",false,null)).thenReturn(2L);
        var ids = List.of(11L,12L);
        when(mapper.participatingCourseIds(ids,"a")).thenReturn(List.of(11L));
        when(mapper.bookmarkedCourseIds(ids,"a")).thenReturn(List.of(12L));
        UserContext.setCurrentUserId("a");
        var first = page();
        assertEquals(true,first.records().getFirst().get("participating"));
        assertEquals(true,first.records().getLast().get("bookmarked"));
        first.records().getFirst().put("title","private");
        UserContext.setCurrentUserId("b");
        var second = page();
        assertFalse(second.records().getFirst().containsKey("title"));
        assertEquals(rows,second.records());
        verify(mapper).participatingCourseIds(ids,"b");
        verify(mapper).bookmarkedCourseIds(ids,"b");
        levels.evictNamespaceLocal("course:list");
        UserContext.clear();
        assertEquals(rows,page().records());
        verify(mapper).list("","","","UG","COMP",false,null,"code",24,0);
        verify(mapper).count("","","","UG","COMP",false,null);
        verify(values).get(GEN);
        verify(mapper,never()).participatingCourseIds(anyList(),isNull());
        verify(mapper,never()).bookmarkedCourseIds(anyList(),isNull());
    }

    @Test void homepageWidgetHitsCacheAtSizeTen() {
        for (int i=0; i<2; i++) service.list("","","","","",false,"code",1,10);
        verify(mapper).list("","","","","",false,null,"code",10,0);
        verify(mapper).count("","","","","",false,null);
    }

    @Test void personalAndSearchPagesBypassCache() {
        UserContext.setCurrentUserId("a");
        for (int i=0; i<2; i++) {
            service.list("","","","UG","COMP",true,"code",1,24);
            service.list("","","graph","UG","COMP",false,"code",1,24);
        }
        verify(mapper,times(2)).list("","","","UG","COMP",true,"a","code",24,0);
        verify(mapper,times(2)).list("","","graph","UG","COMP",false,"a","code",24,0);
        verifyNoInteractions(values);
        for (int size : List.of(1,10,20,24,50)) assertTrue(cache.eligibleList(""," ","",false,3,size));
        assertFalse(cache.eligibleList("","","",false,4,24));
        assertFalse(cache.eligibleList("","","",false,1,25));
        assertFalse(cache.eligibleList("COMP","","",false,1,24));
        assertFalse(cache.eligibleList("","name","",false,1,24));
    }

    @Test void generationChangesOnlyAfterCommitAndCoversEveryVariant() {
        when(mapper.subjects("UG")).thenReturn(List.of(Map.of("subject","COMP")));
        service.subjects("UG").getFirst().clear();
        assertEquals("COMP",service.subjects("UG").getFirst().get("subject"));
        page();
        service.list("","","","PG","MATH",false,"rating",3,1);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            cache.evictAll();
            page();
            verify(values,never()).increment(GEN);
            verify(mapper).list("","","","UG","COMP",false,null,"code",24,0);
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        verify(values).increment(GEN);
        page();
        service.list("","","","PG","MATH",false,"rating",3,1);
        service.subjects("UG");
        verify(mapper,times(2)).list("","","","UG","COMP",false,null,"code",24,0);
        verify(mapper,times(2)).list("","","","PG","MATH",false,null,"rating",1,2);
        verify(mapper,times(2)).subjects("UG");
        verify(values,times(2)).get(GEN);
    }

    @Test void mutationsInvalidatePublicCountsButBookmarkNeedsNoEviction() {
        UserContext.setCurrentUserId("a");
        when(mapper.detail(11,"a")).thenReturn(Map.of("id","11"));
        service.action(11,"bookmark",true);
        verify(values,never()).increment(GEN);
        service.action(11,"join",true);
        service.action(11,"join",false);
        service.action(11,"vote",true);
        service.vote(11,true,4,"Great");
        service.review(11,Map.of("overall",4));
        var admin = new com.hkuer.hkuer.entity.PO.User();
        admin.setId("a");
        admin.setUsertype(1);
        when(userMapper.selectById("a")).thenReturn(admin);
        service.create(Map.of("code","COMP1001","name","Programming","level","UG","subject","COMP"));
        verify(values,times(6)).increment(GEN);
    }
}

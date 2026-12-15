package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.cache.MultiLevelCacheService;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.entity.VO.MeshPage;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.MeshContentMapper;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.messaging.InteractionCacheService;
import com.hkuer.hkuer.messaging.InteractionCacheService.PostState;
import com.hkuer.hkuer.service.userface.ViewCountService;
import com.hkuer.hkuer.utils.UserContext;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MeshFeedCacheServiceTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String,String> values = mock(ValueOperations.class);
    private final ObjectMapper json = new ObjectMapper();
    private final MeshFeedCacheService cache = new MeshFeedCacheService(new MultiLevelCacheService(redis,json));
    private final MeshContentMapper mapper = mock(MeshContentMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final InteractionCacheService states = mock(InteractionCacheService.class);
    private final ViewCountService views = mock(ViewCountService.class);
    private final MeshContentServiceImpl service = new MeshContentServiceImpl(null,mapper,users,null,null,
            null,json,views,null,null,null,states,null,cache);

    @BeforeEach void setup() {
        UserContext.clear();
        when(redis.opsForValue()).thenReturn(values);
        when(states.postStates(nullable(String.class),eq(List.of(7L)))).thenAnswer(i ->
                Map.of(7L,new PostState("author".equals(i.getArgument(0)),false)));
    }

    @AfterEach void clear() { UserContext.clear(); }

    private Map<String,Object> row(int status) {
        return new LinkedHashMap<>(Map.of("id","7","kind","qa","status",status,"authorId","author",
                "content","full text","images","[\"photo\"]","authorName","Name"));
    }

    private MeshPage<Map<String,Object>> page() {
        return new MeshPage<>(List.of(row(1)),1,1,20);
    }

    @Test void guestRedactionAndAuthorFlagsNeverMutatePublishedDetail() {
        when(mapper.detail(7,null,false)).thenReturn(row(1));
        when(mapper.viewerQuestionInteractions(List.of(7L),"author")).thenReturn(List.of(Map.of("postId",7L,"kind","watch")));
        var guest = service.detail(7);
        assertEquals(true,guest.get("locked"));
        assertEquals("",guest.get("content"));
        assertFalse(guest.containsKey("authorId"));
        UserContext.setCurrentUserId("author");
        var mine = service.detail(7);
        assertEquals("full text",mine.get("content"));
        assertEquals(List.of("photo"),mine.get("images"));
        assertEquals(true,mine.get("own"));
        assertEquals(true,mine.get("liked"));
        assertEquals(true,mine.get("watching"));
        assertFalse(mine.containsKey("locked"));
        UserContext.setCurrentUserId("reader");
        var other = service.detail(7);
        assertEquals(false,other.get("own"));
        assertEquals(false,other.get("liked"));
        assertEquals(false,other.get("watching"));
        verify(mapper).detail(7,null,false);
        verify(mapper).commentCounts(List.of(7L));
        verify(views).incrementViewCountAsync(7L,null);
        verify(views).incrementViewCountAsync(7L,"author");
        verify(views).incrementViewCountAsync(7L,"reader");
        verifyNoInteractions(users);
    }

    @Test void publicNullDoesNotHidePendingDetailFromAuthorOrAdmin() {
        when(mapper.detail(7,null,false)).thenReturn(null);
        when(mapper.detail(7,"other",false)).thenReturn(null);
        assertEquals("404",assertThrows(BusinessException.class,() -> service.detail(7)).getCode());
        UserContext.setCurrentUserId("author");
        when(mapper.detail(7,"author",false)).thenReturn(row(4));
        assertEquals(4,service.detail(7).get("status"));
        UserContext.setCurrentUserId("admin");
        User admin = new User();
        admin.setUsertype(1);
        when(users.selectById("admin")).thenReturn(admin);
        when(mapper.detail(7,"admin",true)).thenReturn(row(4));
        assertEquals("full text",service.detail(7).get("content"));
        UserContext.setCurrentUserId("other");
        assertEquals("404",assertThrows(BusinessException.class,() -> service.detail(7)).getCode());
        UserContext.clear();
        assertThrows(BusinessException.class,() -> service.detail(7));
        verify(mapper).detail(7,null,false);
        verify(values,never()).set(anyString(),anyString(),any(Duration.class));
        verifyNoInteractions(views);
    }

    @Test void pageAndHomeCopiesAndPostInvalidation() {
        var first = cache.getOrLoadFeed("qa",1,this::page);
        first.records().getFirst().put("locked",true);
        var second = cache.getOrLoadFeed("qa",1,() -> fail("Expected hit"));
        assertNotSame(first,second);
        assertFalse(second.records().getFirst().containsKey("locked"));
        cache.getOrLoadHome(() -> Map.of("answerCount",1)).clear();
        assertEquals(1,cache.getOrLoadHome(() -> fail("Expected hit")).get("answerCount"));
        cache.getOrLoadDetail(7,() -> row(1)).clear();
        assertEquals("full text",cache.getOrLoadDetail(7,() -> fail("Expected hit")).get("content"));
        cache.evictPost(7,"qa");
        verify(redis).delete(List.of("hkuer:cache:mesh:detail:7"));
        verify(redis).delete(List.of("hkuer:cache:mesh:home"));
        verify(redis).delete(argThat((Collection<String> keys) -> keys.size()==6 &&
                keys.contains("hkuer:cache:mesh:feed:qa:p1:s20") && keys.contains("hkuer:cache:mesh:feed:all:p3:s20")));
        assertNull(cache.getOrLoadDetail(7,() -> null));
        assertEquals(0,cache.getOrLoadFeed("qa",1,() -> new MeshPage<>(List.of(),0,1,20)).total());
        assertEquals(2,cache.getOrLoadHome(() -> Map.of("answerCount",2)).get("answerCount"));
    }

    @Test void neverStoresViewerFieldsOrPrivatePosts() {
        var unsafe = page();
        unsafe.records().getFirst().put("own",true);
        cache.getOrLoadFeed("qa",1,() -> unsafe);
        cache.getOrLoadDetail(7,() -> unsafe.records().getFirst());
        assertNull(cache.getOrLoadDetail(7,() -> row(4)));
        verify(values,never()).set(anyString(),anyString(),any(Duration.class));
        assertFalse(cache.getOrLoadFeed("qa",1,this::page).records().getFirst().containsKey("own"));
        assertFalse(cache.getOrLoadDetail(7,() -> row(1)).containsKey("own"));
    }
}

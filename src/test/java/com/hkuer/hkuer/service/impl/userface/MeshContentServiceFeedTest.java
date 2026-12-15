package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.cache.MultiLevelCacheService;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.MeshContentRequest;
import com.hkuer.hkuer.entity.PO.Board;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.messaging.InteractionCacheService;
import com.hkuer.hkuer.messaging.InteractionCacheService.PostState;
import com.hkuer.hkuer.moderation.PostSubmissionService;
import com.hkuer.hkuer.service.userface.*;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import com.hkuer.hkuer.utils.UserContext;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MeshContentServiceFeedTest {
    private final MeshContentMapper mapper = mock(MeshContentMapper.class);
    private final BoardMapper boards = mock(BoardMapper.class);
    private final PostService posts = mock(PostService.class);
    private final InteractionCacheService states = mock(InteractionCacheService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String,String> values = mock(ValueOperations.class);
    private final Map<String,String> store = new HashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private final MeshFeedCacheService cache = new MeshFeedCacheService(new MultiLevelCacheService(redis,json));
    private final MeshContentServiceImpl service = new MeshContentServiceImpl(mock(PostSubmissionService.class),
            mapper,mock(UserMapper.class),posts,mock(MuteService.class),
            mock(SnowflakeIdGenerator.class),json,mock(ViewCountService.class),null,null,null,states,boards,cache);
    private static final String HOME = "hkuer:cache:mesh:home";
    private static final String QA = "hkuer:cache:mesh:feed:qa:p1:s20";

    @BeforeEach
    void setup() {
        UserContext.clear();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(i -> store.get(i.getArgument(0)));
        doAnswer(i -> {
            Duration ttl = i.getArgument(2);
            String key = i.getArgument(0);
            long base = key.contains(":feed:") ? 15 : 20;
            assertTrue(ttl.toSeconds() >= base && ttl.toSeconds() <= base + (key.contains(":detail:") ? 10 : 5));
            store.put(i.getArgument(0),i.getArgument(1));
            return null;
        }).when(values).set(anyString(),anyString(),any(Duration.class));
        when(states.postStates(nullable(String.class),anyCollection())).thenAnswer(i -> {
            Collection<Long> ids = i.getArgument(1);
            boolean mine = "me".equals(i.getArgument(0));
            Map<Long,PostState> result = new HashMap<>();
            ids.forEach(id -> result.put(id,new PostState(mine,mine)));
            return result;
        });
    }

    @AfterEach void clear() { UserContext.clear(); }

    private Map<String,Object> row(long id,String kind) {
        return new LinkedHashMap<>(Map.of("id",String.valueOf(id),"kind",kind,"status",1,"content","body",
                "authorId","me","authorAvatar","avatar","authorName","John","images","[\"photo\"]","tags","[]"));
    }

    private List<Map<String,Object>> page(String kind) {
        return service.feed(kind,"","","","","",null,"latest",1,20).records();
    }

    @Test void qaUsesBoardAndOnlyItsOwnAggregates() {
        Board board = new Board();
        board.setId(7L);
        when(boards.selectOne(any())).thenReturn(board);
        when(mapper.feed("qa","","","","","",null,7L,"latest",20,0)).thenReturn(List.of(row(1,"qa")));
        when(mapper.commentCounts(List.of(1L))).thenReturn(List.of(Map.of("postId",1L,"cnt",2)));
        when(mapper.answerCounts(List.of(1L))).thenReturn(List.of(Map.of("postId",1L,"cnt",3)));
        when(mapper.sameCounts(List.of(1L))).thenReturn(List.of(Map.of("postId",1L,"cnt",4)));
        UserContext.setCurrentUserId("me");
        when(mapper.viewerQuestionInteractions(List.of(1L),"me")).thenReturn(List.of(Map.of("postId",1L,"kind","dislike")));
        var r = page("qa").getFirst();
        assertEquals(2L,r.get("commentCount"));
        assertEquals(3L,r.get("answerCount"));
        assertEquals(4L,r.get("sameCount"));
        assertEquals(true,r.get("disliked"));
        assertEquals(false,r.get("negotiable"));
        verify(mapper).count("qa","","","","","",null,7L);
        verify(mapper,never()).marketItemsByPostIds(anyList());
        verify(mapper,never()).rentalPostsByPostIds(anyList());
        service.home();
        verify(boards,times(1)).selectOne(any());
    }

    @ParameterizedTest @ValueSource(strings={"job","life","market","rental"})
    void boardPagesSkipUnrelatedQueries(String kind) {
        UserContext.setCurrentUserId("me");
        when(mapper.feed(kind,"","","","","",null,null,"latest",20,0)).thenReturn(List.of(row(5,kind)));
        var r = page(kind).getFirst();
        assertEquals(0L,r.get("answerCount"));
        assertEquals(0L,r.get("sameCount"));
        assertEquals(false,r.get("same"));
        verify(mapper).commentCounts(List.of(5L));
        verify(mapper,never()).answerCounts(anyList());
        verify(mapper,never()).sameCounts(anyList());
        verify(mapper,never()).viewerQuestionInteractions(anyList(),any());
        verify(mapper,never()).marketItemsByPostIds(anyList());
        verify(mapper,never()).rentalPostsByPostIds(anyList());
    }

    @Test void globalSearchHydratesMatchingIdsOnly() {
        when(mapper.feed("","term","","","","",null,null,"latest",20,0))
                .thenReturn(List.of(row(1,"qa"),row(2,"market"),row(3,"rental"),row(4,"life")));
        when(mapper.marketItemsByPostIds(List.of(2L))).thenReturn(List.of(Map.of("postId",2L,"price",99)));
        when(mapper.rentalPostsByPostIds(List.of(3L))).thenReturn(List.of(Map.of("postId",3L,"rent",8800,"negotiable",1)));
        var rows = service.feed("","term","","","","",null,"latest",1,20).records();
        assertEquals(99,rows.get(1).get("price"));
        assertEquals(8800,rows.get(2).get("rent"));
        assertEquals(true,rows.get(2).get("negotiable"));
        assertFalse(rows.get(2).containsKey("postId"));
        verify(mapper).answerCounts(List.of(1L));
        verify(mapper).sameCounts(List.of(1L));
        verify(mapper,never()).viewerQuestionInteractions(anyList(),any());
        verifyNoInteractions(values);
    }

    @Test void cachedRowsArePublicAndRedactionIsPerViewer() {
        var anonymous = row(2,"qa");
        anonymous.put("anonymous",1);
        when(mapper.feed("qa","","","","","",null,null,"latest",20,0)).thenReturn(List.of(row(1,"qa"),anonymous));
        when(mapper.viewerQuestionInteractions(List.of(1L,2L),"me")).thenReturn(List.of(
                Map.of("postId",1L,"kind","same"), Map.of("postId",1L,"kind","watch")));
        page("qa");
        var raw = cache.getOrLoadFeed("qa",1,() -> fail("Expected cached QA")).records().getFirst();
        assertTrue(store.containsKey(QA));
        assertTrue(Collections.disjoint(raw.keySet(),List.of("liked","favorited","same","watching","disliked","own","locked")));
        var guest = page("qa").getFirst();
        assertEquals(true,guest.get("locked"));
        assertEquals("",guest.get("content"));
        assertEquals(List.of(),guest.get("images"));
        assertEquals("登录后查看",guest.get("authorName"));
        assertFalse(guest.containsKey("authorId"));
        UserContext.setCurrentUserId("me");
        var mine = page("qa");
        assertEquals("body",mine.getFirst().get("content"));
        assertEquals(List.of("photo"),mine.getFirst().get("images"));
        assertFalse(mine.getFirst().containsKey("locked"));
        for (String key : List.of("liked","favorited","same","watching","own")) assertEquals(true,mine.getFirst().get(key));
        assertEquals("匿名用户",mine.getLast().get("authorName"));
        assertTrue(Collections.disjoint(mine.getLast().keySet(),List.of("authorId","authorAvatar")));
        assertEquals(true,mine.getLast().get("own"));
        UserContext.setCurrentUserId("other");
        var other = page("qa");
        assertEquals(false,other.getLast().get("own"));
        assertEquals(false,other.getFirst().get("same"));
        assertEquals(false,other.getFirst().get("liked"));
        verify(mapper).feed("qa","","","","","",null,null,"latest",20,0);
        verify(mapper).commentCounts(List.of(1L,2L));
    }

    @Test void redisFailureFallsBackToDatabase() {
        when(values.get(anyString())).thenThrow(new IllegalStateException("offline"));
        doThrow(new IllegalStateException("offline")).when(values).set(anyString(),anyString(),any(Duration.class));
        when(mapper.feed("job","","","","","",null,null,"latest",20,0)).thenReturn(List.of(row(1,"job")));
        assertEquals("body",page("job").getFirst().get("content"));
        assertEquals(0L,service.home().get("answerCount"));
    }

    @Test void homeAndDefaultPagesOnly() {
        service.home();
        service.home();
        verify(mapper).announcements();
        assertTrue(store.containsKey(HOME));
        service.feed("","","","","","",null,"latest",3,20);
        service.feed("","","","","","",null,"latest",4,20);
        service.feed("","","","","","",null,"latest",1,10);
        service.feed("market","","","","","",null,"low",1,20);
        service.feed("qa","","tag","","","",null,"latest",1,20);
        assertEquals(Set.of(HOME,"hkuer:cache:mesh:feed:all:p3:s20"),store.keySet());
        verify(mapper,never()).commentCounts(anyList());
    }

    @Test void writesEvictAffectedPages() {
        UserContext.setCurrentUserId("me");
        when(mapper.detail(1,"me",false)).thenReturn(row(1,"qa"));
        service.answer(1,"Example",false);
        verify(redis).delete(argThat((Collection<String> keys) -> keys.size()==6 && keys.contains(QA)));
        verify(redis).delete(List.of(HOME));
        verify(redis).delete(List.of("hkuer:cache:mesh:detail:1"));
        when(mapper.detail(2,"me",false)).thenReturn(row(2,"market"));
        service.status(2,"sold");
        verify(redis).delete(List.of("hkuer:cache:mesh:detail:2"));
        verify(redis).delete(argThat((Collection<String> keys) -> keys.size()==6
                && keys.contains("hkuer:cache:mesh:feed:market:p2:s20") && !keys.contains(HOME)));
        when(mapper.detail(3,"me",false)).thenReturn(row(3,"job"));
        var request = new MeshContentRequest();
        request.setKind("job");
        request.setTitle("Job title");
        request.setContent("Description");
        when(posts.updatePost(eq(3L),any())).thenReturn(Result.success(3L));
        service.update(3,request);
        verify(redis).delete(List.of("hkuer:cache:mesh:detail:3"));
        verify(redis).delete(argThat((Collection<String> keys) -> keys.contains("hkuer:cache:mesh:feed:job:p3:s20")));
    }

    @Test void invalidationWaitsForCommit() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            cache.evictAll();
            verify(redis,never()).delete(anyCollection());
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
            verify(redis).delete(argThat((Collection<String> keys) -> new HashSet<>(keys).size()==18 && keys.contains(QA)));
            verify(redis).delete(List.of(HOME));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test void detailAndRentalMatchUseExtensions() {
        var listing = row(3,"rental");
        when(mapper.detail(3,null,false)).thenReturn(listing);
        when(mapper.rentalPostsByPostIds(List.of(3L))).thenReturn(List.of(Map.of(
                "postId",3L,"listingStatus","active","rentalType","listing","rent",1000)));
        var candidate = row(4,"rental");
        candidate.putAll(Map.of("authorId","peer","budgetMax",1100,"listingStatus","active"));
        when(mapper.feed("rental","","","wanted","","",null,null,"latest",50,0)).thenReturn(List.of(candidate));
        assertEquals(100,service.matches(3).getFirst().get("matchScore"));
        when(mapper.detail(2,null,false)).thenReturn(row(2,"market"));
        when(mapper.marketItemsByPostIds(List.of(2L))).thenReturn(List.of(Map.of("postId",2L,"price",99)));
        assertEquals(99,service.detail(2).get("price"));
        verify(values).get("hkuer:cache:mesh:detail:2");
    }

    @Test void globalPriceSortPagesBeforeHydration() {
        when(mapper.priceOrderedIds("","","","","","",null,null,"high",20,20)).thenReturn(List.of(4L,2L));
        when(mapper.postsByIds(List.of(4L,2L))).thenReturn(List.of(row(4,"market"),row(2,"life")));
        var result = service.feed("","","","","","",null,"high",2,20);
        assertEquals(List.of("4","2"),result.records().stream().map(r -> r.get("id")).toList());
        verify(mapper).marketItemsByPostIds(List.of(4L));
        verifyNoInteractions(values);
    }

    @Test void renderedSqlSplitsJoinsAndPreservesOrdering() {
        Configuration config = new Configuration();
        config.addMapper(MeshContentMapper.class);
        Map<String,Object> params = new HashMap<>();
        params.put("boardId",1L);
        params.put("keyword","");
        var feed = config.getMappedStatement(MeshContentMapper.class.getName()+".feed");
        var count = config.getMappedStatement(MeshContentMapper.class.getName()+".count");
        for (String kind : List.of("qa","job","life","")) {
            params.put("kind",kind);
            String sql = feed.getBoundSql(params).getSql();
            assertTrue(sql.contains("p.board_id=?"));
            assertFalse(sql.contains("market_item") || sql.contains("rental_post") || sql.contains("(SELECT"));
            assertFalse(count.getBoundSql(params).getSql().contains("LEFT JOIN"));
        }
        params.put("kind","rental");
        String rental = feed.getBoundSql(params).getSql();
        assertTrue(rental.contains("LEFT JOIN rental_post"));
        assertFalse(rental.contains("market_item"));
        params.put("kind","market");
        params.put("sort","low");
        params.put("keyword","brand");
        String market = feed.getBoundSql(params).getSql();
        assertTrue(market.contains("LEFT JOIN market_item"));
        assertTrue(market.contains("mi.price IS NULL, mi.price ASC"));
        assertTrue(market.contains("mi.brand LIKE"));
        assertFalse(market.contains("rental_post"));
        assertTrue(count.getBoundSql(params).getSql().contains("LEFT JOIN market_item"));
        params.put("sort","high");
        assertTrue(feed.getBoundSql(params).getSql().contains("mi.price DESC"));
        params.put("kind","");
        assertTrue(feed.getBoundSql(params).getSql().contains("FROM market_item"));
        String detail = config.getMappedStatement(MeshContentMapper.class.getName()+".detail").getBoundSql(params).getSql();
        assertFalse(detail.contains("market_item") || detail.contains("rental_post") || detail.contains("(SELECT"));
    }
}

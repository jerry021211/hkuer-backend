package com.hkuer.hkuer.service.impl.userface;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.cache.MultiLevelCacheService;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.MeshContentRequest;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.messaging.InteractionCacheService;
import com.hkuer.hkuer.messaging.InteractionCacheService.PostState;
import com.hkuer.hkuer.moderation.PostSubmissionService;
import com.hkuer.hkuer.service.userface.MuteService;
import com.hkuer.hkuer.service.userface.PostService;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import com.hkuer.hkuer.utils.UserContext;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.LongStream;

import static com.hkuer.hkuer.service.impl.userface.MeshContentServiceImpl.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MeshContentCursorAndTagTest {
    private static final LocalDateTime TIME = LocalDateTime.parse("2026-12-15T23:59:59.123");
    private final MeshContentMapper mapper = mock(MeshContentMapper.class);
    private final PostService posts = mock(PostService.class);
    private final InteractionCacheService states = mock(InteractionCacheService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String,String> values = mock(ValueOperations.class);
    private final MultiLevelCacheService levels = new MultiLevelCacheService(redis,json);
    private final MeshContentServiceImpl service = new MeshContentServiceImpl(mock(PostSubmissionService.class),
            mapper,mock(UserMapper.class),posts,mock(MuteService.class),mock(SnowflakeIdGenerator.class),
            json,null,null,null,null,states,mock(BoardMapper.class),new MeshFeedCacheService(levels));

    @BeforeEach void setup() {
        UserContext.clear();
        when(redis.opsForValue()).thenReturn(values);
        when(states.postStates(nullable(String.class),anyCollection())).thenAnswer(i -> {
            Map<Long,PostState> result = new HashMap<>();
            Collection<Long> ids = i.getArgument(1);
            ids.forEach(id -> result.put(id,new PostState(false,false)));
            return result;
        });
    }

    @AfterEach void clear() { UserContext.clear(); }

    private Map<String,Object> row(long id) {
        return new LinkedHashMap<>(Map.of("id",Long.toString(id),"isTop",0,"createdAt",TIME.toString(),
                "kind","job","authorId","me","status",1,"content","body"));
    }

    private String token(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test void cursorPreservesTimePrecisionAndLongIds() {
        var row = row(Long.MAX_VALUE);
        row.put("isTop",1);
        for (Object created : List.of(TIME,Timestamp.valueOf(TIME),TIME.toString())) {
            row.put("createdAt",created);
            String encoded = encodeCursor(row);
            assertEquals(token("1|"+TIME+"|"+Long.MAX_VALUE),encoded);
            assertEquals(new Cursor(1,TIME,Long.MAX_VALUE),decodeCursor(encoded));
        }
    }

    @Test void invalidAndPriceSortedCursorsAreRejectedBeforeQuerying() {
        for (String cursor : List.of("%",token("0|bad|1"),token("0|"+TIME),token("0|"+TIME+"|x"),
                token("2|"+TIME+"|1"),token("0|"+TIME+"|0"))) {
            var error = assertThrows(BusinessException.class,
                    () -> service.feed("","","","","","",null,"latest",1,20,cursor));
            assertEquals("400",error.getCode());
        }
        var error = assertThrows(BusinessException.class,
                () -> service.feed("market","","","","","",null,"low",1,20,encodeCursor(row(7))));
        assertEquals("400",error.getCode());
        verifyNoInteractions(mapper,values);
    }

    @Test void cursorUsesOneExtraRowWithoutCountOrOffsetAndStopsAtEnd() {
        when(mapper.feedCursor("","","求职","","","",null,null,1,TIME,9,3))
                .thenReturn(List.of(row(8),row(7),row(6)));
        var page = service.feed("","","求职","","","",null,"latest",99,2,token("1|"+TIME+"|9"));
        assertEquals(List.of("8","7"),page.records().stream().map(r -> r.get("id")).toList());
        assertTrue(page.hasMore());
        assertEquals(encodeCursor(row(7)),page.nextCursor());
        assertEquals(-1L,page.total());
        assertEquals(0L,page.pages());
        assertEquals(1,page.current());
        verify(mapper).commentCounts(List.of(8L,7L));
        when(mapper.feedCursor("","","求职","","","",null,null,0,TIME,7,3)).thenReturn(List.of(row(6),row(5)));
        var end = service.feed("","","求职","","","",null,"latest",1,2,page.nextCursor());
        assertFalse(end.hasMore());
        assertNull(end.nextCursor());
        verify(mapper,never()).count(any(),any(),any(),any(),any(),any(),any(),any());
        verify(mapper,never()).feed(any(),any(),any(),any(),any(),any(),any(),any(),any(),anyInt(),anyInt());
        verifyNoInteractions(values);
    }

    @Test void offsetPageKeepsCursorAcrossBothCacheLevels() {
        String key = "hkuer:cache:mesh:feed:all:p1:s20";
        var rows = LongStream.range(0,20).mapToObj(i -> row(21-i)).toList();
        when(mapper.feed("","","","","","",null,null,"latest",20,0)).thenReturn(rows);
        when(mapper.count("","","","","","",null,null)).thenReturn(21L);
        var first = service.feed("","","","","","",null,"latest",1,20);
        assertEquals(2L,first.pages());
        assertEquals(encodeCursor(row(2)),first.nextCursor());
        assertTrue(first.hasMore());
        var raw = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(key),raw.capture(),any(Duration.class));
        when(values.get(key)).thenReturn(raw.getValue());
        for (int i=0; i<2; i++) {
            if (i==1) levels.evictNamespaceLocal("mesh:feed");
            var hit = service.feed("","","","","","",null,"latest",1,20," ");
            assertEquals(first.nextCursor(),hit.nextCursor());
            assertTrue(hit.hasMore());
        }
        verify(mapper).count("","","","","","",null,null);
        verify(values,times(2)).get(key);
    }

    @Test void renderedSqlUsesIndexedTagsAndCompositeSeek() {
        var config = new Configuration();
        config.addMapper(MeshContentMapper.class);
        assertTrue(MeshContentMapper.FILTER.contains("post_tag"));
        assertFalse(MeshContentMapper.FILTER.contains("JSON_CONTAINS"));
        for (String method : List.of("feed","count","feedCursor")) {
            var query = config.getMappedStatement(MeshContentMapper.class.getName()+"."+method);
            String sql = query.getBoundSql(Map.of("tag","求职","kind","market","sort","latest")).getSql();
            assertTrue(sql.contains("post_tag pt WHERE pt.post_id=p.id AND pt.tag=?"));
            if (method.equals("feedCursor")) {
                assertTrue(sql.contains("LEFT JOIN market_item"));
                assertFalse(sql.contains("rental_post") || sql.contains("OFFSET") || sql.contains("COUNT("));
                assertTrue(sql.contains("p.is_top < ?"));
                assertTrue(sql.contains("p.created_at < ?"));
                assertTrue(sql.contains("p.id < ?"));
                assertTrue(sql.endsWith("ORDER BY p.is_top DESC, p.created_at DESC, p.id DESC LIMIT ?"));
            }
        }
    }

    @Test void createAndEditKeepJsonAndInvertedTagsInSyncIncludingEmptyEdits() {
        UserContext.setCurrentUserId("me");
        var request = new MeshContentRequest();
        request.setKind("job");
        request.setTitle("Job");
        request.setContent("Description");
        request.setTags(List.of(" 求职 ","","实习","求职"));
        when(posts.insertPost(any())).thenReturn(Result.success(7L));
        service.create(request);
        verify(mapper).insertMeta(7,request,"[]","[\"求职\",\"实习\"]");
        verify(mapper).insertPostTags(7,List.of("求职","实习"));
        when(mapper.detail(7,"me",false)).thenAnswer(i -> row(7));
        when(posts.updatePost(eq(7L),any())).thenAnswer(i -> Result.success(7L));
        request.setTags(List.of(" 招聘","招聘 "," "));
        service.update(7,request);
        verify(mapper).updateMeta(7,request,"[]","[\"招聘\"]");
        var ordered = inOrder(mapper);
        ordered.verify(mapper).deletePostTags(7);
        ordered.verify(mapper).insertPostTags(7,List.of("招聘"));
        request.setTags(List.of(" "));
        service.update(7,request);
        verify(mapper,times(2)).deletePostTags(7);
        verify(mapper,times(2)).insertPostTags(eq(7L),anyList());
    }

    @Test void answerInvalidatesOnlyNotifiedAuthor() {
        var unread = mock(MeshUnreadCacheService.class);
        ReflectionTestUtils.setField(service,"unreadCache",unread);
        UserContext.setCurrentUserId("me");
        when(mapper.detail(7,"me",false)).thenReturn(Map.of("kind","qa","status",1,"authorId","owner"));
        service.answer(7,"reply",true);
        verify(unread).evict("owner");
        when(mapper.detail(8,"me",false)).thenReturn(Map.of("kind","qa","status",1,"authorId","me"));
        service.answer(8,"reply",false);
        verifyNoMoreInteractions(unread);
    }
}

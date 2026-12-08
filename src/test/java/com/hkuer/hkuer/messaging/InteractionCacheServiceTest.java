package com.hkuer.hkuer.messaging;

import com.hkuer.hkuer.entity.PO.Favorite;
import com.hkuer.hkuer.entity.PO.Like;
import com.hkuer.hkuer.mapper.userface.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InteractionCacheServiceTest {
    private StringRedisTemplate redis;
    private ValueOperations<String,String> values;
    private LikeMapper likes;
    private FavoriteMapper favorites;
    private InteractionCacheService cache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        var assistant=new org.apache.ibatis.builder.MapperBuilderAssistant(configuration,"cache-test");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant,Like.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant,Favorite.class);
        redis=mock(StringRedisTemplate.class); values=mock(ValueOperations.class);
        likes=mock(LikeMapper.class); favorites=mock(FavoriteMapper.class);
        when(redis.opsForValue()).thenReturn(values);
        cache=new InteractionCacheService(redis,likes,favorites,mock(TeacherMapper.class),mock(RatingMapper.class));
    }

    @Test
    void anonymousAndEmptyPagesDoNotAccessRedisOrDatabase() {
        assertEquals(new InteractionCacheService.PostState(false,false),cache.postStates(null,List.of(1L)).get(1L));
        assertTrue(cache.postStates("u",List.of()).isEmpty());
        verifyNoInteractions(values,likes,favorites);
    }

    @Test
    void cachedPageUsesViewerScopedKeysWithoutDatabaseQueries() {
        when(values.multiGet(anyCollection())).thenReturn(List.of("1","0","0","1"));
        var states=cache.postStates("viewer",List.of(1L,2L,1L));
        assertEquals(new InteractionCacheService.PostState(true,false),states.get(1L));
        assertEquals(new InteractionCacheService.PostState(false,true),states.get(2L));
        verify(values).multiGet(List.of("hkuer:cache:like:state:viewer:1","hkuer:cache:favorite:state:viewer:1",
                "hkuer:cache:like:state:viewer:2","hkuer:cache:favorite:state:viewer:2"));
        verifyNoInteractions(likes,favorites);
        verify(values,never()).set(anyString(),anyString(),any(Duration.class));
    }

    @Test
    void partialMissesAreLoadedInBatchesAndCacheBothPositiveAndNegativeStates() {
        when(values.multiGet(anyCollection())).thenReturn(Arrays.asList(null,"1",null,null));
        Like like=new Like();like.setTargetId(1L);
        when(likes.selectList(any())).thenReturn(List.of(like));
        when(favorites.selectList(any())).thenReturn(List.of());
        var states=cache.postStates("u",List.of(1L,2L));
        assertEquals(new InteractionCacheService.PostState(true,true),states.get(1L));
        assertEquals(new InteractionCacheService.PostState(false,false),states.get(2L));
        verify(likes,times(1)).selectList(any());verify(favorites,times(1)).selectList(any());
        verify(values).set(eq("hkuer:cache:like:state:u:1"),eq("1"),ttl());
        verify(values).set(eq("hkuer:cache:like:state:u:2"),eq("0"),ttl());
        verify(values).set(eq("hkuer:cache:favorite:state:u:2"),eq("0"),ttl());
    }

    @Test
    void redisReadAndWriteFailureStillReturnsDatabaseState() {
        when(values.multiGet(anyCollection())).thenThrow(new IllegalStateException("offline"));
        doThrow(new IllegalStateException("offline")).when(values).set(anyString(),anyString(),any(Duration.class));
        Favorite favorite=new Favorite();favorite.setTargetId(1L);
        when(likes.selectList(any())).thenReturn(List.of());
        when(favorites.selectList(any())).thenReturn(List.of(favorite));
        assertEquals(new InteractionCacheService.PostState(false,true),cache.postStates("u",List.of(1L)).get(1L));
    }

    private Duration ttl() { return argThat(d -> d.getSeconds()>=300 && d.getSeconds()<=360); }
}

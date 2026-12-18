package com.hkuer.hkuer.audit;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.config.AdminInterceptor;
import com.hkuer.hkuer.config.JwtAuthenticationFilter;
import com.hkuer.hkuer.entity.DTO.UserInsertRequest;
import com.hkuer.hkuer.entity.PO.Post;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.service.impl.userface.*;
import com.hkuer.hkuer.service.userface.*;
import com.hkuer.hkuer.service.userface.AuthSessionService.AccessStatus;
import com.hkuer.hkuer.utils.*;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuditSecurityAndConsistencyTest {

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void jwtFilterBlocksPercentEncodedAndDoubleSlashConsoleBypass() throws Exception {
        JwtUtil jwtUtil = mock(JwtUtil.class);
        UserMapper userMapper = mock(UserMapper.class);
        OnlineService onlineService = mock(OnlineService.class);
        FilterChain chain = mock(FilterChain.class);
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn("normal-user");
        when(jwtUtil.verifyAccessSession("valid-token"))
                .thenReturn(new JwtUtil.AccessVerification(AccessStatus.OK, claims));
        User normal = new User();
        normal.setId("normal-user");
        normal.setUsertype(0);
        when(userMapper.selectById("normal-user")).thenReturn(normal);

        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtUtil, new CookieUtil(), onlineService, userMapper);

        for (String bypassPath : new String[]{"/%63onsole/user/list", "//console/user/update-usertype", "/console;v=1/user/list"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", bypassPath);
            req.setRequestURI(bypassPath);
            req.setCookies(new Cookie("access_token", "valid-token"));
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, chain);
            assertEquals(403, res.getStatus(), "Expected 403 for bypass path: " + bypassPath);
        }
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void adminInterceptorRejectsNonAdminAndAllowsAdmin() throws Exception {
        UserMapper userMapper = mock(UserMapper.class);
        AdminInterceptor interceptor = new AdminInterceptor(userMapper);

        User normal = new User();
        normal.setId("u1");
        normal.setUsertype(0);
        when(userMapper.selectById("u1")).thenReturn(normal);
        UserContext.setCurrentUserId("u1");
        MockHttpServletResponse denied = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(new MockHttpServletRequest(), denied, new Object()));
        assertEquals(403, denied.getStatus());

        User admin = new User();
        admin.setId("a1");
        admin.setUsertype(1);
        when(userMapper.selectById("a1")).thenReturn(admin);
        UserContext.setCurrentUserId("a1");
        assertTrue(interceptor.preHandle(new MockHttpServletRequest(), new MockHttpServletResponse(), new Object()));
    }

    @Test
    void sendVerificationCodeRejectsRegisteredAccountEvenIfCodeNonNull() {
        UserMapper userMapper = mock(UserMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        UserServiceImpl service = new UserServiceImpl(
                userMapper, mock(MeshAccountMapper.class), mock(JwtUtil.class),
                mock(AliyunMailService.class), redis, mock(AttachmentService.class),
                mock(MuteService.class), mock(BanService.class),
                mock(AuthSessionService.class), mock(OnlineService.class));

        User registered = new User();
        registered.setId("u-registered");
        registered.setEmail("student@connect.hku.hk");
        registered.setPassword("$2a$10$hashed");
        registered.setVerificationCode("123456"); // legacy non-null code
        when(userMapper.selectOne(any())).thenReturn(registered);

        Result result = service.sendVerificationCode("student@connect.hku.hk");
        assertEquals("400", result.getCode());
        verify(userMapper, never()).update(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void insertUserClearsVerificationCodeExplicitlyWithNullSqlAndLocksOutBruteForce() throws Exception {
        UserMapper userMapper = mock(UserMapper.class);
        MeshAccountMapper accountMapper = mock(MeshAccountMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        UserServiceImpl service = new UserServiceImpl(
                userMapper, accountMapper, mock(JwtUtil.class),
                mock(AliyunMailService.class), redis, mock(AttachmentService.class),
                mock(MuteService.class), mock(BanService.class),
                mock(AuthSessionService.class), mock(OnlineService.class));

        // 1. Brute-force lockout after 6 attempts
        when(values.increment("registration:attempts:test@connect.hku.hk")).thenReturn(6L);
        UserInsertRequest req = new UserInsertRequest();
        req.setEmail("test@connect.hku.hk");
        req.setUsername("tester");
        req.setNickname("Tester");
        req.setVerificationCode("000000");
        req.setPassword(RSAUtils.encrypt("secret123", service.getKeyPair().getPublic()));
        Result locked = service.insertUser(req);
        assertEquals("429", locked.getCode());
        verify(userMapper).delete(any());

        // 2. Successful upgrade sets verification_code = null via UpdateWrapper
        reset(userMapper, accountMapper, values);
        when(values.increment("registration:attempts:test@connect.hku.hk")).thenReturn(1L);
        User temp = new User();
        temp.setId("temp_123");
        temp.setEmail("test@connect.hku.hk");
        temp.setVerificationCode("123456");
        temp.setCreatedAt(LocalDateTime.now());
        when(userMapper.selectOne(any())).thenReturn(null, null, temp);
        when(userMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        when(accountMapper.lockRegistrationSequence()).thenReturn(10L);

        req.setVerificationCode("123456");
        Result ok = service.insertUser(req);
        assertEquals("200", ok.getCode());

        ArgumentCaptor<UpdateWrapper<User>> captor = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(userMapper).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertTrue(sqlSet.contains("verification_code="), "UpdateWrapper must explicitly write verification_code=null");
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    void payUtilVerifiesValidAndRejectsTamperedSign() {
        Map<String, Object> params = new HashMap<>();
        params.put("pid", "1001");
        params.put("out_trade_no", "PAY_001");
        params.put("money", "10.00");
        String sign = PayUtil.generateSign(params, "secret-key");
        params.put("sign", sign);
        assertTrue(PayUtil.verifySign(params, "secret-key"));
        params.put("sign", "0".repeat(32));
        assertFalse(PayUtil.verifySign(params, "secret-key"));
    }

    @Test
    void conversationRejectsAnonymousPostContextAndUsesLockingRead() {
        MeshSocialMapper mapper = mock(MeshSocialMapper.class);
        MeshContentMapper content = mock(MeshContentMapper.class);
        MuteService mute = mock(MuteService.class);
        SnowflakeIdGenerator ids = mock(SnowflakeIdGenerator.class);
        MeshSocialServiceImpl social = new MeshSocialServiceImpl(
                mapper, mock(MeshAccountMapper.class), mock(UserMapper.class), content,
                mock(UserService.class), mute, ids, new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(MeshUnreadCacheService.class));

        UserContext.setCurrentUserId("u1");
        when(mapper.profile("u2")).thenReturn(Map.of("userId", "u2"));
        when(content.detail(99L, "u1", false))
                .thenReturn(Map.of("status", 1, "anonymous", true, "authorId", "u2"));

        BusinessException ex = assertThrows(BusinessException.class, () -> social.conversation("u2", 99L));
        assertEquals("400", ex.getCode());
        assertTrue(ex.getMsg().contains("匿名"));

        // Non-anonymous concurrent conversation uses existingForUpdate
        when(mapper.existing("u1", "u2", 0L)).thenReturn(null);
        when(ids.nextId()).thenReturn(500L);
        when(mapper.existingForUpdate("u1", "u2", 0L)).thenReturn("500");
        assertEquals("500", social.conversation("u2", 0L));
        verify(mapper).existingForUpdate("u1", "u2", 0L);
    }

    @Test
    void deletePostCleansMeshChildrenAndClosesPendingAppeals() {
        PostMapper postMapper = mock(PostMapper.class);
        PostContentMapper postContentMapper = mock(PostContentMapper.class);
        CommentRelationMapper relMapper = mock(CommentRelationMapper.class);
        CommentArticleMapper artMapper = mock(CommentArticleMapper.class);
        LikeMapper likeMapper = mock(LikeMapper.class);
        FavoriteMapper favMapper = mock(FavoriteMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        ContentModerationMapper modMapper = mock(ContentModerationMapper.class);
        MeshContentMapper meshMapper = mock(MeshContentMapper.class);
        PostAppealMapper appealMapper = mock(PostAppealMapper.class);
        MeshFeedCacheService feedCache = mock(MeshFeedCacheService.class);

        PostServiceImpl service = new PostServiceImpl(
                postMapper, postContentMapper, mock(BoardMapper.class), likeMapper, favMapper,
                userMapper, artMapper, relMapper, mock(ViewCountService.class),
                mock(com.hkuer.hkuer.messaging.InteractionCacheService.class),
                mock(AttachmentService.class), mock(ContentSecurityService.class),
                mock(com.hkuer.hkuer.moderation.PostModerationService.class),
                mock(com.hkuer.hkuer.moderation.PostSubmissionService.class),
                modMapper);
        ReflectionTestUtils.setField(service, "meshContentMapper", meshMapper);
        ReflectionTestUtils.setField(service, "postAppealMapper", appealMapper);
        ReflectionTestUtils.setField(service, "feedCache", feedCache);

        UserContext.setCurrentUserId("author1");
        Post post = new Post();
        post.setId(42L);
        post.setAuthorId("author1");
        when(postMapper.selectByIdForUpdate(42L)).thenReturn(post);
        User user = new User();
        user.setId("author1");
        user.setUsertype(0);
        when(userMapper.selectById("author1")).thenReturn(user);
        when(postMapper.deleteById(42L)).thenReturn(1);

        Result res = service.deletePost(42L);
        assertEquals("200", res.getCode());
        verify(meshMapper).deletePostTags(42L);
        verify(meshMapper).deleteQuestionInteractions(42L);
        verify(meshMapper).deleteAnswerLikesByQuestion(42L);
        verify(meshMapper).deleteAnswersByQuestion(42L);
        verify(meshMapper).deleteMarketItem(42L);
        verify(meshMapper).deleteRentalPost(42L);
        verify(meshMapper).deletePostMeta(42L);
        verify(appealMapper).update(isNull(), any());
        verify(feedCache).evictPost(42L, null);
    }
}

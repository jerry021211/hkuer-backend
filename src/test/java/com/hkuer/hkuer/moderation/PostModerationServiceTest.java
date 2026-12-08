package com.hkuer.hkuer.moderation;

import com.hkuer.hkuer.entity.PO.*;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.messaging.InteractionOutboxService;
import com.hkuer.hkuer.utils.UserContext;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.*;
import org.springframework.transaction.TransactionDefinition;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostModerationServiceTest {
    private final ContentModerationMapper tasks = mock(ContentModerationMapper.class);
    private final PostMapper posts = mock(PostMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final InteractionOutboxService outbox = mock(InteractionOutboxService.class);
    private final com.hkuer.hkuer.service.userface.AdSensitiveWordService adWords = mock(com.hkuer.hkuer.service.userface.AdSensitiveWordService.class);
    private final Post post = new Post();
    private final ContentModerationTask task = new ContentModerationTask();
    private PostModerationService service;
    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        var manager = new AbstractPlatformTransactionManager() {
            protected Object doGetTransaction() { return new Object(); }
            protected void doBegin(Object transaction, TransactionDefinition definition) {}
            protected void doCommit(DefaultTransactionStatus status) {}
            protected void doRollback(DefaultTransactionStatus status) {}
        };
        service = new PostModerationService(tasks,posts,users,outbox,new TransactionTemplate(manager),
                mock(ObjectProvider.class),mock(MeshAdminMapper.class),mock(SnowflakeIdGenerator.class),adWords);
        post.setId(1L); post.setAuthorId("author"); post.setContentVersion(2L); post.setStatus(4);
        task.setTaskId("task"); task.setPostId(1L); task.setContentVersion(2L); task.setClaimToken("token"); task.setAttempts(1); task.setStatus("QUEUED");
        when(posts.selectByIdForUpdate(1L)).thenReturn(post);
    }
    @AfterEach void cleanup() { UserContext.clear(); }
    @Test void olderVersionCannotPublishNewContent() {
        task.setContentVersion(1L);
        service.finish(task, ModerationResult.pass());
        verify(tasks).finish(eq("task"),eq("token"),eq("SUPERSEDED"),isNull(),isNull(),isNull(),eq(0));
        verify(posts,never()).update(any(),any());
    }
    @Test void adminHideWinsOverLateMachineApproval() {
        post.setStatus(2);
        service.finish(task, ModerationResult.pass());
        verify(posts,never()).update(any(),any());
    }
    @Test void expiredOwnerCannotChangePostEvenOnCurrentVersion() {
        when(tasks.finish(any(),any(),any(),any(),any(),any(),anyInt())).thenReturn(0);
        service.finish(task,ModerationResult.pass());
        verify(posts,never()).update(any(),any());
    }
    @Test void providerOutageLeavesPostUnpublishedAndSchedulesDurableRetry() {
        when(tasks.finish(any(),any(),any(),any(),any(),any(),anyInt())).thenReturn(1);
        service.finish(task,new ModerationResult(ModerationResult.Outcome.RETRY,"timeout",null));
        verify(tasks).finish(eq("task"),eq("token"),eq("RETRY_WAIT"),anyString(),eq("timeout"),isNull(),intThat(n -> n>=10));
        verify(posts,never()).update(any(),any());
    }
    @Test void duplicateClaimDoesNotReturnWork() {
        when(tasks.lock("task")).thenReturn(task); when(tasks.claim(any(),any(),anyInt())).thenReturn(0);
        assertNull(service.claim(new ModerationMessage("e","task",1,2)));
    }
    @Test void statusDoesNotExposeAnAnonymousAuthorsReviewToOtherUsers() {
        when(posts.selectById(1L)).thenReturn(post);
        UserContext.setCurrentUserId("another");
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->service.status(1L));
        verify(tasks,never()).current(anyLong(),anyLong());
        verifyNoInteractions(adWords);
        verify(tasks,never()).content(anyLong());
    }

    @Test void adHoldExplainsCurrentMatchesWithoutChangingStatusOrLeakingTechnicalDetails() {
        UserContext.setCurrentUserId("author"); post.setStatus(3);
        task.setTextSnapshot("欢迎关注，免费领取资料"); task.setReason("人工安全审核通过");
        task.setLastError("private provider error");
        when(posts.selectById(1L)).thenReturn(post); when(tasks.current(1L,2L)).thenReturn(task);
        when(adWords.getAdSensitiveWords(task.getTextSnapshot())).thenReturn(java.util.Set.of("领取","免费","关注"));
        var status = service.status(1L);
        assertEquals("AD_REVIEW",status.get("reviewStatus"));
        assertTrue(status.get("reason").toString().contains("广告待处理"));
        assertEquals(java.util.List.of("免费","关注","领取"),status.get("matchedAdWords"));
        assertFalse(status.containsKey("lastError")); assertFalse(status.containsKey("textSnapshot"));
        verify(posts,never()).update(any(),any()); verify(tasks,never()).content(anyLong());
    }

    @Test void adHoldWithoutCurrentMatchesDoesNotInventAKeywordOrPromiseAutomaticRelease() {
        UserContext.setCurrentUserId("author"); post.setStatus(3); task.setTextSnapshot("已修改的普通内容");
        when(posts.selectById(1L)).thenReturn(post); when(tasks.current(1L,2L)).thenReturn(task);
        when(adWords.getAdSensitiveWords(task.getTextSnapshot())).thenReturn(java.util.Set.of());
        var status = service.status(1L);
        assertEquals(java.util.List.of(),status.get("matchedAdWords"));
        assertTrue(status.get("reason").toString().contains("此前的广告待处理状态仍未解除"));
    }

    @Test void legacyAdHoldUsesVisibleTextAndExcludesHtmlAttributes() {
        UserContext.setCurrentUserId("author"); post.setStatus(3); post.setTitle("你好"); post.setContentVersion(0L);
        when(posts.selectById(1L)).thenReturn(post);
        when(tasks.content(1L)).thenReturn("<p>免费领取</p><img src='https://example.com/ad.png'>");
        when(adWords.getAdSensitiveWords("你好 免费领取")).thenReturn(java.util.Set.of("免费"));
        assertEquals(java.util.List.of("免费"),service.status(1L).get("matchedAdWords"));
        verify(adWords).getAdSensitiveWords("你好 免费领取");
    }

    @Test void rejectionPreservesProviderOrManualReasonAndHasFallbackWhenMissing() {
        UserContext.setCurrentUserId("author"); post.setStatus(5);
        when(posts.selectById(1L)).thenReturn(post); when(tasks.current(1L,2L)).thenReturn(task);
        task.setReason("内容包含违规信息（辱骂），请修改");
        assertEquals(task.getReason(),service.status(1L).get("reason"));
        task.setReason("请删除针对他人的侮辱性描述");
        assertEquals(task.getReason(),service.status(1L).get("reason"));
        task.setReason(" ");
        assertTrue(service.status(1L).get("reason").toString().contains("暂未提供具体原因"));
        verifyNoInteractions(adWords);
    }
}

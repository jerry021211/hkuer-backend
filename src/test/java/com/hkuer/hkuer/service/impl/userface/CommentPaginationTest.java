package com.hkuer.hkuer.service.impl.userface;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hkuer.hkuer.entity.PO.*;
import com.hkuer.hkuer.entity.VO.*;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.service.userface.MuteService;
import com.hkuer.hkuer.utils.SensitiveWordFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CommentPaginationTest {
    @Mock MuteService mute;
    @Mock CommentArticleMapper roots;
    @Mock CommentRelationMapper replies;
    @Mock UserMapper users;
    @Mock SensitiveWordFilter filter;
    @Mock PostMapper posts;
    CommentServiceImpl service;
    final LocalDateTime time = LocalDateTime.of(2026, 10, 20, 10, 0);

    @BeforeEach void setUp() {
        service = new CommentServiceImpl(mute, roots, replies, users, filter, posts);
        Post post = new Post();
        post.setStatus(1);
        when(posts.selectById(10L)).thenReturn(post);
    }

    CommentArticle root(long id) {
        CommentArticle root = new CommentArticle();
        root.setCallId(id); root.setPostId(10L); root.setUserId("root-author");
        root.setContentMd("root " + id); root.setStatus(1); root.setCreatedAt(time);
        return root;
    }

    CommentRelation reply(long id, Long parent) {
        CommentRelation reply = new CommentRelation();
        reply.setReId(id); reply.setCallId(100L); reply.setPostId(10L);
        reply.setParentReId(parent); reply.setReUserId("author-" + id);
        reply.setReComment("reply " + id); reply.setCreatedAt(time); reply.setStatus(1);
        return reply;
    }

    User user(String id) {
        User user = new User(); user.setId(id); user.setNickname("name-" + id); return user;
    }

    @SuppressWarnings("unchecked")
    @Test void rootsAreBoundedAndCursorUsesLastReturnedRowWithStableTieBreaker() {
        when(roots.selectCount(any())).thenReturn(3L);
        when(roots.selectList(any())).thenReturn(List.of(root(103), root(102), root(101)), List.of(root(101)));
        when(replies.selectMaps(any())).thenReturn(List.of(Map.of("call_id", 103L, "reply_count", 25L)));
        when(users.selectList(any())).thenReturn(List.of(user("root-author")));

        var first = (CommentPage<CommentThreadResponse>) service.pageByPostId(10L, 2, null).getData();
        assertEquals(List.of(103L, 102L), first.records().stream().map(CommentThreadResponse::getCallId).toList());
        assertEquals(3, first.total()); assertTrue(first.hasMore());
        assertEquals(25, first.records().getFirst().getReplyCount());
        assertTrue(first.records().getFirst().getReplies().isEmpty());
        verify(replies, never()).selectList(any());
        String decoded = new String(Base64.getUrlDecoder().decode(first.nextCursor()), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(time + "|102", decoded);

        var second = (CommentPage<CommentThreadResponse>) service.pageByPostId(10L, 2, first.nextCursor()).getData();
        assertEquals(101L, second.records().getFirst().getCallId());
        assertFalse(second.hasMore()); assertNull(second.nextCursor());
        ArgumentCaptor<QueryWrapper<CommentArticle>> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(roots, times(2)).selectList(query.capture());
        String sql = query.getValue().getSqlSegment();
        assertTrue(sql.contains("created_at <"));
        assertTrue(sql.contains("created_at ="));
        assertTrue(sql.contains("call_id <"));
        assertTrue(sql.contains("ORDER BY created_at DESC,call_id DESC"));
        assertTrue(sql.endsWith("LIMIT 3"));
        assertTrue(query.getValue().getParamNameValuePairs().containsValue(102L));
        verify(roots, never()).selectById(any()); // a deleted cursor row does not break pagination
    }

    @SuppressWarnings("unchecked")
    @Test void repliesResolveParentOutsidePageWithoutLoadingTheWholeThread() {
        when(roots.selectById(100L)).thenReturn(root(100));
        when(replies.selectCount(any())).thenReturn(3L);
        when(replies.selectList(any())).thenReturn(
                List.of(reply(203, 199L), reply(202, null), reply(201, null)), List.of(reply(199, null)));
        when(users.selectList(any())).thenReturn(List.of(user("author-203"), user("author-199"), user("root-author")));

        var page = (CommentPage<ReplyResponse>) service.pageReplies(10L, 100L, 2, null).getData();
        assertEquals(2, page.records().size()); assertTrue(page.hasMore());
        assertEquals("author-199", page.records().getFirst().getToUserId());
        assertEquals("name-author-199", page.records().getFirst().getToNickname());
        assertEquals("root-author", page.records().get(1).getToUserId());
        assertTrue(page.records().getFirst().getChildren().isEmpty());
        ArgumentCaptor<QueryWrapper<CommentRelation>> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(replies, times(2)).selectList(query.capture());
        assertTrue(query.getAllValues().getFirst().getSqlSegment().endsWith("LIMIT 3"));
        assertEquals("re_id,re_user_id", query.getValue().getSqlSelect());
        assertTrue(query.getValue().getSqlSegment().contains("call_id ="));
        verify(users, times(1)).selectList(any());
    }

    @Test void rootFromAnotherPostCannotExposeReplies() {
        CommentArticle root = root(100); root.setPostId(11L);
        when(roots.selectById(100L)).thenReturn(root);
        assertThrows(BusinessException.class, () -> service.pageReplies(10L, 100L, 10, null));
        verifyNoInteractions(replies, users);
    }

    @Test void hiddenPostCannotExposeComments() {
        Post post = new Post(); post.setStatus(0);
        when(posts.selectById(10L)).thenReturn(post);
        assertThrows(BusinessException.class, () -> service.pageByPostId(10L, 20, null));
        assertThrows(BusinessException.class, () -> service.pageReplies(10L, 100L, 10, null));
        verifyNoInteractions(roots, replies, users);
    }

    @Test void hiddenRootCannotExposeReplies() {
        CommentArticle root = root(100); root.setStatus(0);
        when(roots.selectById(100L)).thenReturn(root);
        assertThrows(BusinessException.class, () -> service.pageReplies(10L, 100L, 10, null));
        verifyNoInteractions(replies, users);
    }

    @Test void malformedCursorIsRejectedBeforeQueryingComments() {
        for (String cursor : List.of("not-a-cursor!", Base64.getUrlEncoder().encodeToString("bad-date|1".getBytes()), "a".repeat(161))) {
            assertThrows(BusinessException.class, () -> service.pageByPostId(10L, 20, cursor));
        }
        verifyNoInteractions(roots, replies, users);
    }

    @SuppressWarnings("unchecked")
    @Test void pageSizeIsCappedAndEmptyPagesDoNotQueryUsersOrReplyBodies() {
        when(roots.selectCount(any())).thenReturn(0L);
        when(roots.selectList(any())).thenReturn(List.of());
        var page = (CommentPage<?>) service.pageByPostId(10L, Integer.MAX_VALUE, null).getData();
        assertTrue(page.records().isEmpty()); assertFalse(page.hasMore()); assertNull(page.nextCursor());
        ArgumentCaptor<QueryWrapper<CommentArticle>> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(roots).selectList(query.capture());
        assertTrue(query.getValue().getSqlSegment().endsWith("LIMIT 51"));
        verifyNoInteractions(replies, users);
    }
}

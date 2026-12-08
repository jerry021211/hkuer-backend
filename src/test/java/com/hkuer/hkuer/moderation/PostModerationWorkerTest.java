package com.hkuer.hkuer.moderation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.PO.ContentModerationTask;
import com.hkuer.hkuer.service.userface.ContentSecurityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostModerationWorkerTest {
    private PostModerationService service;
    private ContentSecurityService security;
    private PostModerationWorker worker;
    private ContentModerationTask task;
    private final ModerationMessage message = new ModerationMessage("event", "task", 1, 2);
    @BeforeEach void setup() {
        service = mock(PostModerationService.class); security = mock(ContentSecurityService.class);
        worker = new PostModerationWorker(service, security, new ObjectMapper());
        ReflectionTestUtils.setField(worker,"requestsPerSecond",100);
        task = new ContentModerationTask(); task.setTextSnapshot("safe");
        when(service.claim(message)).thenReturn(task); when(service.renew(task)).thenReturn(true);
    }
    @Test void duplicateOrSupersededDeliveryDoesNotCallCloud() throws Exception {
        when(service.claim(message)).thenReturn(null);
        worker.process(message);
        verifyNoInteractions(security); verify(service, never()).finish(any(), any());
    }
    @Test void checksRiskAtEndOfLongArticleAndDoesNotPublishPartialSuccess() throws Exception {
        task.setTextSnapshot("安".repeat(1250) + "RISK");
        when(security.inspectText(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).contains("RISK")
                ? new ModerationResult(ModerationResult.Outcome.REJECT,"修改末段", "request") : ModerationResult.pass());
        worker.process(message);
        verify(service).finish(task,new ModerationResult(ModerationResult.Outcome.REJECT,"修改末段","request"));
        verify(security,times(3)).inspectText(anyString());
    }
    @Test void transientFailureIsPersistedAsRetryNotRejection() throws Exception {
        when(security.inspectText(anyString())).thenThrow(new IllegalStateException("timeout"));
        worker.process(message);
        var result = ArgumentCaptor.forClass(ModerationResult.class);
        verify(service).finish(eq(task), result.capture());
        assertEquals(ModerationResult.Outcome.RETRY,result.getValue().outcome());
    }
    @Test void lostLeaseStopsCallingProvider() throws Exception {
        when(service.renew(task)).thenReturn(false);
        worker.process(message);
        verifyNoInteractions(security); verify(service,never()).finish(any(),any());
    }
    @Test void failedResultCommitEscapesListenerForRecovery() {
        when(security.inspectText(anyString())).thenReturn(ModerationResult.pass());
        doThrow(new IllegalStateException("database offline")).when(service).finish(any(),any());
        assertThrows(IllegalStateException.class,()->worker.process(message));
    }
    @Test void unicodeChunksCoverEveryCharacterAndOverlapBoundaries() {
        String text = "A".repeat(590) + "😀".repeat(80) + "末段".repeat(320);
        var chunks = ModerationText.chunks(text);
        assertTrue(chunks.stream().allMatch(s -> s.codePointCount(0,s.length()) <= 600));
        StringBuilder restored = new StringBuilder(chunks.getFirst());
        for (int i=1;i<chunks.size();i++) restored.append(chunks.get(i).substring(chunks.get(i).offsetByCodePoints(0,60)));
        assertEquals(text,restored.toString());
    }
}

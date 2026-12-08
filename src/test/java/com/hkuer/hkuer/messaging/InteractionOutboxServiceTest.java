package com.hkuer.hkuer.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.PO.OutboxEvent;
import com.hkuer.hkuer.mapper.userface.OutboxEventMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.stream.IntStream;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class InteractionOutboxServiceTest {
    private OutboxEventMapper mapper;
    private RabbitTemplate rabbit;
    private InteractionOutboxService service;

    @BeforeEach
    void setup() {
        mapper = mock(OutboxEventMapper.class);
        rabbit = mock(RabbitTemplate.class);
        service = new InteractionOutboxService(mapper, new ObjectMapper(), rabbit);
        service.startWorkers();
        when(mapper.claim(anyString(), anyString(), anyInt())).thenReturn(1);
        when(mapper.complete(anyString(), anyString())).thenReturn(1);
        when(mapper.retry(anyString(), anyString(), anyString(), anyInt(), anyInt())).thenReturn(1);
        when(mapper.selectReady(anyInt())).thenReturn(List.of(event("event-1")));
    }

    @AfterEach
    void stop() { service.stopWorkers(); }

    @Test
    void brokerAckCompletesOnlyTheCurrentClaim() {
        confirm(true, false);
        service.publishPendingEvents();
        verify(mapper).complete(eq("event-1"), matches("[0-9a-f]{32}"));
        verify(mapper, never()).retry(anyString(), anyString(), anyString(), anyInt(), anyInt());
        org.mockito.ArgumentCaptor<Message> message = org.mockito.ArgumentCaptor.forClass(Message.class);
        org.mockito.ArgumentCaptor<CorrelationData> correlation = org.mockito.ArgumentCaptor.forClass(CorrelationData.class);
        verify(rabbit).send(anyString(), anyString(), message.capture(), correlation.capture());
        assertEquals("event-1", message.getValue().getMessageProperties().getMessageId());
        assertTrue(correlation.getValue().getId().matches("[0-9a-f]{32}"));
    }

    @Test
    void brokerNackSchedulesRetry() {
        confirm(false, false);
        service.publishPendingEvents();
        verify(mapper, never()).complete(anyString(), anyString());
        verify(mapper).retry(eq("event-1"), anyString(), contains("RabbitMQ"), eq(10), eq(900));
    }

    @Test
    void ackWithUnroutableReturnDoesNotMarkPublished() {
        confirm(true, true);
        service.publishPendingEvents();
        verify(mapper, never()).complete(anyString(), anyString());
        verify(mapper).retry(eq("event-1"), anyString(), contains("RabbitMQ"), eq(10), eq(900));
    }

    @Test
    void sendFailureSchedulesRetry() {
        doThrow(new IllegalStateException("Injected broker disconnect"))
                .when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        service.publishPendingEvents();
        verify(mapper, never()).complete(anyString(), anyString());
        verify(mapper).retry(eq("event-1"), anyString(), contains("disconnect"), eq(10), eq(900));
    }

    @Test
    void failedClaimNeverPublishes() {
        when(mapper.claim(anyString(), anyString(), anyInt())).thenReturn(0);
        service.publishPendingEvents();
        verifyNoInteractions(rabbit);
        verify(mapper, never()).complete(anyString(), anyString());
    }

    @Test
    void pollHasBoundedBatchBudgetEvenWithContinuousBacklog() {
        when(mapper.selectReady(100)).thenReturn(IntStream.range(0, 100).mapToObj(i -> event("e-" + i)).toList());
        confirm(true, false);
        service.publishPendingEvents();
        verify(mapper, times(10)).selectReady(100);
        verify(mapper, times(1000)).complete(anyString(), anyString());
    }

    @Test
    void disabledOutboxDoesNotPoll() {
        ReflectionTestUtils.setField(service, "messagingEnabled", false);
        service.publishPendingEvents();
        verify(mapper, never()).selectReady(anyInt());
    }

    @Test
    void shutdownDoesNotClaimUnscheduledWork() {
        service.stopWorkers();
        service.publishPendingEvents();
        verify(mapper, never()).claim(anyString(), anyString(), anyInt());
        verifyNoInteractions(rabbit);
    }

    private void confirm(boolean ack, boolean returned) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            if (returned) correlation.setReturned(new ReturnedMessage(invocation.getArgument(2),
                    312, "NO_ROUTE", "exchange", "routing"));
            correlation.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "Injected NACK"));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    private OutboxEvent event(String id) {
        OutboxEvent event = new OutboxEvent();
        event.setEventId(id);
        event.setPayload("{}");
        event.setRoutingKey("interaction.post.like.changed");
        return event;
    }

    @Test
    void cacheInvalidationRunsOnlyAfterCommitAndFailureKeepsDurableEvent() {
        InteractionCacheService cache=mock(InteractionCacheService.class);
        ReflectionTestUtils.setField(service,"localCache",cache);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.append(InteractionEventTypes.POST_LIKE_CHANGED,"POST","1","u");
            verify(mapper).insertPending(any());
            verifyNoInteractions(cache);
            doThrow(new IllegalStateException("Redis offline")).when(cache).evict(any());
            assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit));
            verify(cache).evict(argThat(e -> e.actorId().equals("u") && e.aggregateId().equals("1")));
            verify(mapper,never()).complete(anyString(),anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void rollbackDoesNotInvalidateCache() {
        InteractionCacheService cache=mock(InteractionCacheService.class);
        ReflectionTestUtils.setField(service,"localCache",cache);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.append(InteractionEventTypes.POST_FAVORITE_CHANGED,"POST","1","u");
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verifyNoInteractions(cache);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}

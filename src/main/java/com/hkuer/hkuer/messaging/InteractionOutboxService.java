package com.hkuer.hkuer.messaging;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.config.RabbitMqConfig;
import com.hkuer.hkuer.entity.PO.OutboxEvent;
import com.hkuer.hkuer.mapper.userface.OutboxEventMapper;
import com.hkuer.hkuer.entity.PO.ContentModerationTask;
import com.hkuer.hkuer.moderation.ModerationMessage;
import com.hkuer.hkuer.moderation.PostModerationWorker;
import com.hkuer.hkuer.moderation.ModerationProcessLog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Service
@Slf4j
@RequiredArgsConstructor
public class InteractionOutboxService {

    private static final String STATUS_NEW = "NEW";
    private static final String STATUS_PUBLISHED = "PUBLISHED";
    private static final int MAX_RETRIES = 10;

    private final OutboxEventMapper outboxEventMapper;
    private final ObjectMapper objectMapper;
    private final RabbitTemplate rabbitTemplate;

    @org.springframework.beans.factory.annotation.Value("${mesh.messaging-enabled:true}")
    private boolean messagingEnabled = true;
    @org.springframework.beans.factory.annotation.Value("${mesh.local-outbox:false}")
    private boolean localOutbox;
    @org.springframework.beans.factory.annotation.Autowired
    private InteractionCacheService localCache;

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<PostModerationWorker> moderationWorker;

    @Value("${mesh.outbox.workers:4}")
    private int workerCount = 4;
    @Value("${mesh.outbox.batch-size:100}")
    private int batchSize = 100;
    @Value("${mesh.outbox.max-batches-per-run:10}")
    private int maxBatchesPerRun = 10;
    @Value("${mesh.outbox.lease-seconds:30}")
    private int leaseSeconds = 30;
    @Value("${mesh.outbox.slow-retry-seconds:900}")
    private int slowRetrySeconds = 900;
    private final AtomicBoolean draining = new AtomicBoolean();
    private ThreadPoolExecutor workers;

    @PostConstruct
    void startWorkers() {
        if (workerCount < 1 || workerCount > 32 || batchSize < 1 || batchSize > 1000
                || maxBatchesPerRun < 1 || maxBatchesPerRun > 100
                || leaseSeconds < 10 || slowRetrySeconds < 60) {
            throw new IllegalArgumentException("Invalid mesh.outbox settings");
        }
        AtomicInteger threadIds = new AtomicInteger();
        workers = new ThreadPoolExecutor(workerCount, workerCount, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(workerCount), runnable -> {
                    Thread thread = new Thread(runnable, "outbox-" + threadIds.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    void stopWorkers() {
        if (workers == null) return;
        workers.shutdown();
        try {
            if (!workers.awaitTermination(15, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 必须由业务事务内部调用，业务数据和 Outbox 才会一起提交或一起回滚。
     */
    public void append(String eventType, String aggregateType, String aggregateId, String actorId) {
        String eventId = UUID.randomUUID().toString().replace("-", "");
        LocalDateTime now = LocalDateTime.now();
        InteractionEventMessage message = new InteractionEventMessage(
                eventId, eventType, aggregateType, aggregateId, actorId, now.toString(), 1);

        OutboxEvent event = new OutboxEvent();
        event.setEventId(eventId);
        event.setAggregateType(aggregateType);
        event.setAggregateId(aggregateId);
        event.setEventType(eventType);
        event.setRoutingKey(InteractionEventTypes.routingKey(eventType));
        event.setPayload(toJson(message));
        event.setStatus(STATUS_NEW);
        event.setRetryCount(0);
        event.setNextRetryAt(now);
        event.setCreatedAt(now);
        // Scheduling timestamps come from the same DB clock as claim/retry/lease checks.
        outboxEventMapper.insertPending(event);
        // Make the next request see the committed state without waiting for MQ delivery.
        // The durable event still retries invalidation if Redis is unavailable here.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        localCache.evict(message);
                    } catch (Exception e) {
                        log.warn("提交后缓存失效失败，交由 Outbox 重试，eventId: {}", eventId, e);
                    }
                }
            });
        }
    }

    /** The caller's transaction persists the content, task and delivery request together. */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void appendModeration(ContentModerationTask task) {
        String eventId = UUID.randomUUID().toString().replace("-", "");
        OutboxEvent event = new OutboxEvent();
        event.setEventId(eventId);
        event.setAggregateType("POST");
        event.setAggregateId(task.getPostId().toString());
        event.setEventType(ModerationMessage.EVENT_TYPE);
        event.setRoutingKey(ModerationMessage.ROUTING_KEY);
        try {
            event.setPayload(objectMapper.writeValueAsString(new ModerationMessage(
                    eventId, task.getTaskId(), task.getPostId(), task.getContentVersion())));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("审核事件序列化失败", e);
        }
        outboxEventMapper.insertPending(event);
        ModerationProcessLog.committed("OUTBOX_SAVED", task.getPostId(), task.getContentVersion(), task.getTaskId(), eventId, "投递事件已提交");
    }

    @Scheduled(fixedDelayString = "${mesh.outbox.poll-delay-ms:1000}", initialDelay = 5000)
    public void publishPendingEvents() {
        if ((!messagingEnabled && !localOutbox) || !draining.compareAndSet(false, true)) return;
        try {
            for (int batch = 0; batch < maxBatchesPerRun; batch++) {
                List<OutboxEvent> events = outboxEventMapper.selectReady(batchSize);
                if (events.isEmpty()) return;
                if (!publishBatch(events) || events.size() < batchSize) return;
            }
        } finally {
            draining.set(false);
        }
    }

    private boolean publishBatch(List<OutboxEvent> events) {
        AtomicInteger next = new AtomicInteger();
        AtomicInteger claimed = new AtomicInteger();
        AtomicBoolean failed = new AtomicBoolean();
        List<Future<?>> tasks = new ArrayList<>();
        for (int i = 0; i < Math.min(workerCount, events.size()); i++) {
            try {
                tasks.add(workers.submit(() -> {
                for (int index; !failed.get() && (index = next.getAndIncrement()) < events.size();) {
                    OutboxEvent event = events.get(index);
                    String token = UUID.randomUUID().toString().replace("-", "");
                    try {
                        // Claim inside the worker so time spent waiting never consumes a lease.
                        if (outboxEventMapper.claim(event.getEventId(), token, leaseSeconds) != 1) continue;
                        claimed.incrementAndGet();
                        logModeration(event, "DELIVERY_START", "开始投递 mode=" + (localOutbox ? "LOCAL" : "RABBITMQ"));
                        try {
                            if (localOutbox && ModerationMessage.EVENT_TYPE.equals(event.getEventType()))
                                moderationWorker.getObject().process(objectMapper.readValue(event.getPayload(), ModerationMessage.class));
                            else if (localOutbox) localCache.evict(objectMapper.readValue(event.getPayload(), InteractionEventMessage.class));
                            else publish(event, token);
                            if (outboxEventMapper.complete(event.getEventId(), token) != 1) {
                                log.warn("Outbox lease lost after delivery, eventId: {}", event.getEventId());
                                logModeration(event, "DELIVERY_LEASE_LOST", "投递后租约失效，可能重复投递");
                            } else logModeration(event, "OUTBOX_PUBLISHED", "投递状态已保存 mode=" + (localOutbox ? "LOCAL" : "RABBITMQ"));
                        } catch (Exception e) {
                            failed.set(true); // Finish in-flight work; stop claiming on this instance for this poll.
                            markRetry(event, token, e);
                        }
                    } catch (Exception e) {
                        failed.set(true); // If a DB write fails, lease expiry makes the event recoverable.
                        log.error("Outbox processing failed; expired claims will be recovered, eventId: {}", event.getEventId(), e);
                        logModeration(event, "DELIVERY_ERROR", "等待租约恢复 errorType=" + e.getClass().getSimpleName());
                    }
                }
                }));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                failed.set(true);
                break; // Shutdown may race this poll; still join every task already submitted.
            }
        }
        // Do not release the local re-entry guard while old tasks are still running.
        boolean interrupted = false;
        for (Future<?> task : tasks) {
            boolean done = false;
            while (!done) {
                try {
                    task.get();
                    done = true;
                } catch (InterruptedException e) {
                    interrupted = true;
                    failed.set(true);
                } catch (java.util.concurrent.ExecutionException e) {
                    failed.set(true);
                    log.error("Outbox worker failed", e.getCause());
                    done = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return !failed.get() && claimed.get() > 0;
    }

    @Scheduled(cron = "0 30 3 * * ?")
    public void cleanPublishedEvents() {
        int deleted = outboxEventMapper.delete(new QueryWrapper<OutboxEvent>()
                .eq("status", STATUS_PUBLISHED)
                .lt("published_at", LocalDateTime.now().minusDays(7)));
        if (deleted > 0) {
            log.info("已清理过期 Outbox 事件: {}", deleted);
        }
    }

    private void publish(OutboxEvent event, String token) throws Exception {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(event.getEventId());
        Message message = new Message(event.getPayload().getBytes(StandardCharsets.UTF_8), properties);

        // Keep the message ID stable for deduplication, but correlate each send attempt separately.
        CorrelationData correlationData = new CorrelationData(token);
        rabbitTemplate.send(RabbitMqConfig.EVENT_EXCHANGE, event.getRoutingKey(), message, correlationData);
        CorrelationData.Confirm confirm = correlationData.getFuture().get(5, TimeUnit.SECONDS);
        if (!confirm.isAck()) {
            throw new IllegalStateException("RabbitMQ 未确认消息: " + confirm.getReason());
        }
        if (correlationData.getReturned() != null) {
            throw new IllegalStateException("RabbitMQ 消息没有匹配到队列");
        }
        logModeration(event, "BROKER_CONFIRMED", "RabbitMQ确认接收且无路由退回；不代表审核完成");
    }

    private void markRetry(OutboxEvent event, String token, Exception exception) {
        if (exception instanceof InterruptedException) Thread.currentThread().interrupt();
        if (outboxEventMapper.retry(event.getEventId(), token, truncate(exception.getMessage()),
                MAX_RETRIES, slowRetrySeconds) == 0) {
            log.warn("Ignoring failure from expired Outbox owner, eventId: {}", event.getEventId());
            logModeration(event, "DELIVERY_LEASE_LOST", "忽略过期投递者的失败结果");
            return;
        }
        OutboxEvent stored = outboxEventMapper.selectById(event.getEventId());
        logModeration(event, "DELIVERY_RETRY", "投递重试已保存 status=" + (stored == null ? "unknown" : stored.getStatus())
                + " retryCount=" + (stored == null ? "unknown" : stored.getRetryCount())
                + " nextRetryAt=" + (stored == null ? "unknown" : stored.getNextRetryAt())
                + " errorType=" + exception.getClass().getSimpleName());
        if (stored != null && "FAILED".equals(stored.getStatus())) {
            log.error("Outbox requires attention; retrying every {} seconds, eventId: {}, retryCount: {}",
                    slowRetrySeconds, event.getEventId(), stored.getRetryCount(), exception);
        } else {
            log.warn("Outbox delivery failed; retry scheduled, eventId: {}", event.getEventId(), exception);
        }
    }

    private String toJson(InteractionEventMessage message) {
        try {
            return objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("互动事件序列化失败", e);
        }
    }

    private void logModeration(OutboxEvent event, String stage, String detail) {
        if (!ModerationMessage.EVENT_TYPE.equals(event.getEventType())) return;
        ModerationMessage message = null;
        try { message = objectMapper.readValue(event.getPayload(), ModerationMessage.class); }
        catch (Exception ignored) { /* Do not put malformed payloads or exception messages into the process log. */ }
        ModerationProcessLog.write(stage, event.getAggregateId(), message == null ? null : message.contentVersion(),
                message == null ? null : message.taskId(), event.getEventId(), detail);
    }

    private String truncate(String message) {
        if (message == null) {
            return "unknown error";
        }
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }
}

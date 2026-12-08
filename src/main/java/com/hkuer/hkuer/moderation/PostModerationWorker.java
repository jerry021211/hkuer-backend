package com.hkuer.hkuer.moderation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.config.RabbitMqConfig;
import com.hkuer.hkuer.exception.ContentRiskException;
import com.hkuer.hkuer.service.userface.ContentSecurityService;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
public class PostModerationWorker {
    private final PostModerationService service;
    private final ContentSecurityService security;
    private final ObjectMapper json;
    @Value("${mesh.moderation.requests-per-second:2}") private int requestsPerSecond = 2;
    private long nextPermit;

    @RabbitListener(queues = RabbitMqConfig.MODERATION_QUEUE, containerFactory = "moderationListenerFactory")
    public void consume(org.springframework.amqp.core.Message message) throws Exception {
        try {
            process(json.readValue(message.getBody(), ModerationMessage.class));
        } catch (Exception e) {
            ModerationProcessLog.write("CONSUMER_ERROR", null, null, null, message.getMessageProperties().getMessageId(),
                    "监听器未正常返回 errorType=" + e.getClass().getSimpleName());
            throw e;
        }
    }

    public void process(ModerationMessage message) throws InterruptedException {
        ModerationProcessLog.write("RECEIVED", message.postId(), message.contentVersion(), message.taskId(), message.eventId(), "收到审核事件");
        var task = service.claim(message);
        if (task == null) {
            ModerationProcessLog.write("SKIPPED", message.postId(), message.contentVersion(), message.taskId(), message.eventId(), "重复、过期或不可领取的任务");
            return;
        }
        ModerationProcessLog.write("CLAIMED", message.postId(), message.contentVersion(), message.taskId(), message.eventId(), "已领取 attempt=" + task.getAttempts());
        ModerationResult result = ModerationResult.pass();
        int chunkIndex = 0;
        for (String chunk : ModerationText.chunks(task.getTextSnapshot())) {
            rateLimit();
            if (!service.renew(task)) {
                ModerationProcessLog.write("LEASE_LOST", message.postId(), message.contentVersion(), message.taskId(), message.eventId(), "续租失败，停止本次处理");
                return;
            }
            chunkIndex++;
            long started = System.nanoTime();
            ModerationProcessLog.write("CLOUD_REQUEST", message.postId(), message.contentVersion(), message.taskId(), message.eventId(),
                    "调用配置的审核服务 chunk=" + chunkIndex + " chars=" + chunk.codePointCount(0, chunk.length()));
            try { result = security.inspectText(chunk); }
            catch (ContentRiskException e) { result = new ModerationResult(ModerationResult.Outcome.REJECT, e.getMsg(), null); }
            catch (Exception e) { result = new ModerationResult(ModerationResult.Outcome.RETRY, "审核服务暂时不可用", null); }
            if (result == null) result = new ModerationResult(ModerationResult.Outcome.ERROR, "审核结果为空", null);
            ModerationProcessLog.write("CLOUD_RESULT", message.postId(), message.contentVersion(), message.taskId(), message.eventId(),
                    "chunk=" + chunkIndex + " outcome=" + result.outcome() + " elapsedMs="
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " requestId=" + result.requestId());
            if (result.outcome() != ModerationResult.Outcome.PASS) break;
        }
        service.finish(task, result); // Return only after the result/retry transaction has committed.
        ModerationProcessLog.write("HANDLER_DONE", message.postId(), message.contentVersion(), message.taskId(), message.eventId(),
                "处理器正常返回；MQ模式由监听容器随后确认消息，最终业务状态见结果提交日志");
    }

    private void rateLimit() throws InterruptedException {
        long wait;
        synchronized (this) {
            if (requestsPerSecond < 1 || requestsPerSecond > 100) throw new IllegalStateException("Invalid moderation rate");
            long now = System.nanoTime();
            long slot = Math.max(now, nextPermit);
            wait = slot - now;
            nextPermit = slot + TimeUnit.SECONDS.toNanos(1) / requestsPerSecond;
        }
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
    }
}

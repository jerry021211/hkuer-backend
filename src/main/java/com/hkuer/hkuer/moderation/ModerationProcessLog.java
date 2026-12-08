package com.hkuer.hkuer.moderation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Operational metadata only: never pass content, credentials, raw responses or exception messages. */
public final class ModerationProcessLog {
    private static final Logger LOG = LoggerFactory.getLogger("moderation.process");
    private ModerationProcessLog() {}

    public static void write(String stage, Object postId, Object version, String taskId, String eventId, String detail) {
        LOG.info("stage={} postId={} version={} taskId={} eventId={} {}",
                safe(stage), safe(postId), safe(version), safe(taskId), safe(eventId), safe(detail));
    }

    public static void committed(String stage, Object postId, Object version, String taskId, String eventId, String detail) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { write(stage, postId, version, taskId, eventId, detail); }
            });
        } else write(stage, postId, version, taskId, eventId, detail);
    }

    private static String safe(Object value) {
        if (value == null) return "-";
        String text = value.toString().replaceAll("[\\p{Cntrl}]", "_");
        return text.substring(0, Math.min(text.length(), 300));
    }
}

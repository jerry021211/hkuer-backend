package com.hkuer.hkuer.moderation;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import static org.junit.jupiter.api.Assertions.*;

class ModerationProcessLogTest {
    @Test void committedEventsAreNotLoggedForRolledBackTransactions() {
        Logger logger = (Logger) LoggerFactory.getLogger("moderation.process");
        ListAppender<ILoggingEvent> captured = new ListAppender<>(); captured.start(); logger.addAppender(captured);
        var manager = new AbstractPlatformTransactionManager() {
            protected Object doGetTransaction() { return new Object(); }
            protected void doBegin(Object transaction, TransactionDefinition definition) {}
            protected void doCommit(DefaultTransactionStatus status) {}
            protected void doRollback(DefaultTransactionStatus status) {}
        };
        try {
            var tx = new TransactionTemplate(manager);
            tx.executeWithoutResult(s -> {
                ModerationProcessLog.committed("APPROVED", 1, 2, "task", "event", "已提交");
                assertTrue(captured.list.isEmpty()); s.setRollbackOnly();
            });
            assertTrue(captured.list.isEmpty());
            tx.executeWithoutResult(s -> ModerationProcessLog.committed("APPROVED", 1, 2, "task", "event", "已提交"));
            assertEquals(1,captured.list.size());
            assertTrue(captured.list.getFirst().getFormattedMessage().contains("postId=1 version=2 taskId=task eventId=event"));
        } finally { logger.detachAppender(captured); captured.stop(); }
    }

    @Test void UntrustedIdentifiersCannotInjectLogLines() {
        Logger logger = (Logger) LoggerFactory.getLogger("moderation.process");
        ListAppender<ILoggingEvent> captured = new ListAppender<>(); captured.start(); logger.addAppender(captured);
        try {
            ModerationProcessLog.write("RECEIVED", 1, 2, "task\r\nforged", "event\tforged", "requestId=a\nb");
            String line = captured.list.getFirst().getFormattedMessage();
            assertFalse(line.contains("\n")); assertFalse(line.contains("\r")); assertFalse(line.contains("\t"));
        } finally { logger.detachAppender(captured); captured.stop(); }
    }
}

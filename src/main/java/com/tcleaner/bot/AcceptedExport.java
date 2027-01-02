package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

final class AcceptedExport {
    private static final Logger log = LoggerFactory.getLogger(AcceptedExport.class);

    private AcceptedExport() {
    }

    static String queueInfo(UserSession session, String taskId, ExportJobProducer producer,
                            QueueDisplayBuilder display, BotLanguage language) {
        session.accepted(taskId);
        try {
            return display.build(language, producer.getUserQueuePosition(taskId));
        } catch (DataAccessException ex) {
            log.warn("Queue position unavailable for accepted task {}", taskId, ex);
            return "";
        }
    }
}

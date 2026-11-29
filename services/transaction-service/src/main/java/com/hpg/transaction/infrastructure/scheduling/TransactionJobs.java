package com.hpg.transaction.infrastructure.scheduling;

import com.hpg.messaging.consumer.ProcessedEvents;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Housekeeping. Every consumed event leaves a {@code processed_events} marker; without this job the table grows
 * by one row per event forever. Markers are only needed while Kafka can still redeliver the event.
 */
@Component
@ConditionalOnProperty(name = "hpg.transaction.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class TransactionJobs {

    /** Topics keep events 7 days; keep markers comfortably longer (same as refund- and notification-service). */
    static final Duration PROCESSED_EVENTS_RETENTION = Duration.ofDays(14);

    private static final Logger log = LoggerFactory.getLogger(TransactionJobs.class);

    private final ProcessedEvents processedEvents;
    private final Clock clock;

    public TransactionJobs(ProcessedEvents processedEvents, Clock clock) {
        this.processedEvents = processedEvents;
        this.clock = clock;
    }

    @Scheduled(cron = "0 23 * * * *")
    @SchedulerLock(name = "transaction-housekeeping")
    public void housekeeping() {
        int deleted = processedEvents.purgeOlderThan(clock.instant().minus(PROCESSED_EVENTS_RETENTION));
        if (deleted > 0) {
            log.info("Purged {} processed-event markers older than {}", deleted, PROCESSED_EVENTS_RETENTION);
        }
    }
}

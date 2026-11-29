package com.hpg.transaction.infrastructure.scheduling;

import com.hpg.messaging.consumer.ProcessedEvents;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class TransactionJobsTest {

    @Test
    void housekeepingPurgesMarkersOlderThanFourteenDays() {
        ProcessedEvents processed = mock(ProcessedEvents.class);
        Clock clock = Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC);

        new TransactionJobs(processed, clock).housekeeping();

        verify(processed).purgeOlderThan(Instant.parse("2026-11-15T10:00:00Z"));
    }
}

package com.hpg.messaging.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The relay pipelines sends across keys but never lets an event overtake an earlier event of the same key.
 * Database and Kafka are mocks; OutboxRelayIT (payment-service) covers the real thing.
 */
class OutboxRelayTest {

    record Pending(long id, String key) {
    }

    /** Fake outbox: returns the given rows and records what was marked published / failed. */
    static final class FakeDb {
        final List<Long> published = new ArrayList<>();
        final List<Long> failed = new ArrayList<>();
        final JdbcTemplate jdbc;

        @SuppressWarnings("unchecked")
        FakeDb(List<Pending> rows) {
            jdbc = mock(JdbcTemplate.class, invocation -> switch (invocation.getMethod().getName()) {
                case "queryForObject" -> Boolean.TRUE;                      // advisory lock taken
                case "query" -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    List<Object> out = new ArrayList<>();
                    for (int i = 0; i < rows.size(); i++) {
                        out.add(mapper.mapRow(resultSet(rows.get(i)), i));
                    }
                    yield out;
                }
                case "batchUpdate" -> {
                    List<Object[]> args = invocation.getArgument(1);
                    args.forEach(a -> published.add((Long) a[1]));
                    yield new int[args.size()];
                }
                case "update" -> {
                    Object[] args = invocation.getArguments();
                    failed.add((Long) args[args.length - 1]);
                    yield 1;
                }
                default -> null;
            });
        }

        private static ResultSet resultSet(Pending p) throws Exception {
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong(1)).thenReturn(p.id());
            when(rs.getString(2)).thenReturn("evt-" + p.id());
            when(rs.getString(3)).thenReturn("TestEvent");
            when(rs.getString(4)).thenReturn("test.events.v1");
            when(rs.getString(5)).thenReturn(p.key());
            when(rs.getString(6)).thenReturn("{}");
            return rs;
        }
    }

    private static OutboxRelay relay(FakeDb db, KafkaTemplate<String, String> kafka) {
        return new OutboxRelay(db.jdbc, new TransactionTemplate(mock(PlatformTransactionManager.class)), kafka,
                new OutboxRelayProperties(false, Duration.ofMillis(500), 100, Duration.ofSeconds(5), Duration.ofDays(7)),
                Clock.systemUTC());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendsDifferentKeysWithoutWaitingButSameKeyOnlyAfterTheEarlierOneIsAcknowledged() {
        FakeDb db = new FakeDb(List.of(new Pending(1, "A"), new Pending(2, "B"), new Pending(3, "A"), new Pending(4, "C")));
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        List<String> sendOrder = new ArrayList<>();
        Map<String, CompletableFuture<Object>> lastFutureByKey = new HashMap<>();
        List<Boolean> earlierSameKeyDoneWhenSent = new ArrayList<>();
        List<Integer> unacknowledgedWhenSent = new ArrayList<>();
        List<CompletableFuture<Object>> all = new ArrayList<>();
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            ProducerRecord<String, String> record = inv.getArgument(0);
            CompletableFuture<Object> previous = lastFutureByKey.get(record.key());
            if (previous != null) {
                earlierSameKeyDoneWhenSent.add(previous.isDone());
            }
            unacknowledgedWhenSent.add((int) all.stream().filter(f -> !f.isDone()).count());
            sendOrder.add(record.key());
            // Kafka acknowledges a little later, on another thread.
            CompletableFuture<Object> ack = new CompletableFuture<>();
            ack.completeOnTimeout("ok", 50, TimeUnit.MILLISECONDS);
            lastFutureByKey.put(record.key(), ack);
            all.add(ack);
            return ack;
        });

        int published = relay(db, kafka).publishBatch();

        assertThat(published).isEqualTo(4);
        assertThat(sendOrder).containsExactly("A", "B", "A", "C");
        assertThat(earlierSameKeyDoneWhenSent).containsExactly(true);   // the second A waited for the first
        assertThat(unacknowledgedWhenSent.get(1)).isEqualTo(1);          // B went out while A was still in flight
        assertThat(db.published).containsExactly(1L, 2L, 3L, 4L);
        assertThat(db.failed).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void afterAFailureNoLaterEventOfThatKeyIsSentAndOnlyAcknowledgedRowsAreMarked() {
        FakeDb db = new FakeDb(List.of(new Pending(1, "A"), new Pending(2, "B"), new Pending(3, "A"), new Pending(4, "C")));
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        List<String> sendOrder = new ArrayList<>();
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            ProducerRecord<String, String> record = inv.getArgument(0);
            sendOrder.add(record.key());
            return "A".equals(record.key())
                    ? CompletableFuture.failedFuture(new IllegalStateException("broker unavailable"))
                    : CompletableFuture.completedFuture("ok");
        });

        int published = relay(db, kafka).publishBatch();

        assertThat(sendOrder).containsExactly("A", "B");   // the second A must not overtake the failed first A
        assertThat(published).isEqualTo(1);
        assertThat(db.published).containsExactly(2L);
        assertThat(db.failed).containsExactly(1L);        // attempts/last_error recorded; retried next round
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSendThatThrowsStopsTheBatch() {
        FakeDb db = new FakeDb(List.of(new Pending(1, "A"), new Pending(2, "B"), new Pending(3, "C")));
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            ProducerRecord<String, String> record = inv.getArgument(0);
            if ("B".equals(record.key())) {
                throw new IllegalStateException("producer closed");
            }
            return CompletableFuture.completedFuture("ok");
        });

        int published = relay(db, kafka).publishBatch();

        assertThat(published).isEqualTo(1);
        assertThat(db.published).containsExactly(1L);
        assertThat(db.failed).containsExactly(2L);
    }
}

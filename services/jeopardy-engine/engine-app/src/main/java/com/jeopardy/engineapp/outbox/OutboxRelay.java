package com.jeopardy.engineapp.outbox;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.core.model.CrossOrderSignal;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.core.model.JourneyKeys;
import com.jeopardy.engine.store.OutboxStore;
import com.jeopardy.engine.store.StoreCodec;
import com.jeopardy.engineapp.ops.EngineMetrics;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Delivers committed outbox messages (spec 004, FR-031..FR-033): live updates and alerts to the notifications topic,
 * cross-order signals back to the journey topic. A claim is marked SENT only after Kafka acknowledged every send of
 * it; if anything fails, nothing is marked and the claim's lease expires, so delivery is at least once.
 * {@code ANALYTICS} messages are never claimed here (the ClickHouse writer of spec 007 drains them).
 */
public final class OutboxRelay {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    static final List<String> TYPES = List.of(OutboxStore.TYPE_MUTATION, OutboxStore.TYPE_CROSS_ORDER_SIGNAL);

    private final OutboxStore outbox;
    private final Producer<String, String> producer;
    private final String notificationsTopic;
    private final String journeyTopic;
    private final EngineMetrics metrics;
    private final Clock clock;
    private final String owner;
    private final long leaseMs;
    private final int batchSize;
    private final Duration ackTimeout;

    public OutboxRelay(OutboxStore outbox, Producer<String, String> producer, String notificationsTopic,
                       String journeyTopic, EngineMetrics metrics, Clock clock, String owner, long leaseMs,
                       int batchSize, Duration ackTimeout) {
        this.outbox = outbox;
        this.producer = producer;
        this.notificationsTopic = notificationsTopic;
        this.journeyTopic = journeyTopic;
        this.metrics = metrics;
        this.clock = clock;
        this.owner = owner;
        this.leaseMs = leaseMs;
        this.batchSize = batchSize;
        this.ackTimeout = ackTimeout;
    }

    /** Relays until the outbox has fewer than a batch waiting (bounded). @return messages marked sent */
    public int runOnce() {
        int sent = 0;
        for (int round = 0; round < 20; round++) {
            List<OutboxStore.Message> claimed = outbox.claim(TYPES, clock.millis(), owner, leaseMs, batchSize);
            if (claimed.isEmpty()) {
                break;
            }
            sent += deliver(claimed);
            if (claimed.size() < batchSize) {
                break;
            }
        }
        return sent;
    }

    private int deliver(List<OutboxStore.Message> claimed) {
        long now = clock.millis();
        List<Future<RecordMetadata>> acks = new ArrayList<>();
        int ui = 0;
        int alerts = 0;
        int signals = 0;
        for (OutboxStore.Message m : claimed) {
            if (OutboxStore.TYPE_MUTATION.equals(m.type())) {
                EntityMutation mu = StoreCodec.mutation(m.payload());
                if (mu.getEntityKey() == null) {
                    continue;
                }
                acks.add(producer.send(new ProducerRecord<>(notificationsTopic, mu.getEntityKey(), NotificationJson.uiUpdate(mu, now))));
                ui++;
                if (mu.shouldPage()) {
                    acks.add(producer.send(new ProducerRecord<>(notificationsTopic, mu.getEntityKey(), NotificationJson.alert(mu, now))));
                    alerts++;
                }
            } else {
                CrossOrderSignal sig = StoreCodec.signal(m.payload());
                String journeyKey = JourneyKeys.ofEntityKey(sig.getTargetEntityKey());
                if (journeyKey == null) {
                    LOG.warn("Cross-order signal {} has no target entity key; dropped", m.id());
                    continue;
                }
                CanonicalEvent ev = SignalEvents.toEvent(sig, m.id().toHexString(), now);
                RecordHeaders h = new RecordHeaders();
                h.add("jeopardy.event.id", ev.getEventId().getBytes(StandardCharsets.UTF_8));
                h.add("jeopardy.source.journey", m.journeyKey() == null ? new byte[0] : m.journeyKey().getBytes(StandardCharsets.UTF_8));
                acks.add(producer.send(new ProducerRecord<>(journeyTopic, null, journeyKey, CanonicalEventCodec.toJson(ev), h)));
                signals++;
            }
        }
        producer.flush();
        long deadline = System.nanoTime() + ackTimeout.toNanos();
        try {
            for (Future<RecordMetadata> ack : acks) {
                ack.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.warn("Outbox relay: {} sends not acknowledged, the claim is retried after its lease: {}", acks.size(), e.toString());
            return 0;
        }
        Date sentAt = new Date(clock.millis());
        int marked = 0;
        for (OutboxStore.Message m : claimed) {
            if (outbox.markSent(m, sentAt)) {
                marked++;
            }
        }
        metrics.relayed("ui", ui);
        metrics.relayed("alert", alerts);
        metrics.relayed("signal", signals);
        return marked;
    }
}

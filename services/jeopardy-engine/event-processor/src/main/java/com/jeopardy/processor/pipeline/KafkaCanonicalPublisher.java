package com.jeopardy.processor.pipeline;

import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.internals.RecordHeaders;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes canonical events keyed by journey key (spec 003, FR-015). The producer is idempotent with
 * {@code acks=all} (configured by the app); this class waits for every acknowledgement before returning, so a batch is
 * committed only once all its events are on {@code jeopardy.journey-events.v1}.
 *
 * <p>Headers carry the source position for triage: {@code jeopardy.lane}, {@code jeopardy.source.topic},
 * {@code jeopardy.source.partition}, {@code jeopardy.source.offset}, {@code jeopardy.event.id}.
 */
public final class KafkaCanonicalPublisher implements CanonicalPublisher {

    private final Producer<String, String> producer;
    private final String topic;
    private final Duration ackTimeout;

    public KafkaCanonicalPublisher(Producer<String, String> producer, String topic, Duration ackTimeout) {
        this.producer = producer;
        this.topic = topic;
        this.ackTimeout = ackTimeout;
    }

    @Override
    public void publishAll(List<OutgoingEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        List<Future<RecordMetadata>> acks = new ArrayList<>(events.size());
        for (OutgoingEvent e : events) {
            RecordHeaders h = new RecordHeaders();
            h.add("jeopardy.lane", bytes(e.laneId()));
            h.add("jeopardy.source.topic", bytes(e.sourceTopic()));
            h.add("jeopardy.source.partition", bytes(Integer.toString(e.sourcePartition())));
            h.add("jeopardy.source.offset", bytes(Long.toString(e.sourceOffset())));
            h.add("jeopardy.event.id", bytes(e.eventId()));
            acks.add(producer.send(new ProducerRecord<>(topic, null, e.journeyKey(), e.json(), h)));
        }
        producer.flush();
        long deadline = System.nanoTime() + ackTimeout.toNanos();
        for (Future<RecordMetadata> ack : acks) {
            try {
                ack.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new PublishException("interrupted while waiting for publish acknowledgements", ex);
            } catch (ExecutionException ex) {
                throw new PublishException("publish to " + topic + " failed: " + ex.getCause().getMessage(), ex.getCause());
            } catch (TimeoutException ex) {
                throw new PublishException("publish to " + topic + " not acknowledged within " + ackTimeout, ex);
            }
        }
    }

    private static byte[] bytes(String s) {
        return (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
    }

    public static final class PublishException extends RuntimeException {
        public PublishException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

package com.jeopardy.engineapp.consume;

import com.jeopardy.engine.store.engine.WatermarkStore;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.common.TopicPartition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/** One consumer's in-memory view of its assigned partitions, reported to {@code watermarks} (spec 004, FR-010). */
final class PartitionProgress {

    private static final class State {
        Long maxEventTimeMs;
        long lastRecordAtMs;
    }

    private final Map<Integer, State> states = new HashMap<>();

    void assigned(Collection<TopicPartition> partitions, long nowMs) {
        for (TopicPartition tp : partitions) {
            State s = new State();
            s.lastRecordAtMs = nowMs; // a new owner treats the partition as just active: safe, never early
            states.put(tp.partition(), s);
        }
    }

    void revoked(Collection<TopicPartition> partitions) {
        partitions.forEach(tp -> states.remove(tp.partition()));
    }

    /** Called for committed records only. */
    void applied(int partition, long eventTimeMs, long nowMs) {
        State s = states.computeIfAbsent(partition, p -> new State());
        if (eventTimeMs > 0 && (s.maxEventTimeMs == null || eventTimeMs > s.maxEventTimeMs)) {
            s.maxEventTimeMs = eventTimeMs;
        }
        s.lastRecordAtMs = nowMs;
    }

    List<WatermarkStore.Partition> snapshot(Consumer<?, ?> consumer, String topic, String owner, long nowMs) {
        List<WatermarkStore.Partition> out = new ArrayList<>();
        states.forEach((p, s) -> {
            boolean caughtUp;
            try {
                OptionalLong lag = consumer.currentLag(new TopicPartition(topic, p));
                caughtUp = lag.isPresent() && lag.getAsLong() == 0;
            } catch (IllegalStateException e) {
                caughtUp = false; // not assigned any more
            }
            out.add(new WatermarkStore.Partition(p, s.maxEventTimeMs, s.lastRecordAtMs, caughtUp, owner, nowMs));
        });
        return out;
    }
}

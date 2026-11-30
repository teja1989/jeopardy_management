package com.jeopardy.processor.lane;

import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.engine.store.lanes.TopicLaneStore.StoredLane;
import com.jeopardy.processor.pipeline.BundleHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;

/**
 * Keeps the running lanes in line with {@code topic_lanes} (spec 003, FR-002, FR-003). Called on a schedule; each call
 * starts new enabled lanes, restarts lanes whose revision or thread count changed, and stops disabled or removed ones.
 * A lane whose topic or adapter is missing is reported as ERROR and re-checked on the next call.
 */
public final class LaneManager {

    private static final Logger LOG = LoggerFactory.getLogger(LaneManager.class);

    /** The threads running one revision of one lane. */
    private static final class Running {
        final StoredLane lane;
        final List<LaneWorker> workers;
        final List<Thread> threads;

        Running(StoredLane lane, List<LaneWorker> workers, List<Thread> threads) {
            this.lane = lane;
            this.workers = workers;
            this.threads = threads;
        }

        boolean alive() {
            return threads.stream().anyMatch(Thread::isAlive);
        }

        void stop(long joinMs) {
            workers.forEach(LaneWorker::stop);
            long deadline = System.currentTimeMillis() + joinMs;
            for (Thread t : threads) {
                try {
                    t.join(Math.max(1, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private final TopicLaneStore lanes;
    private final BundleHolder bundles;
    private final ToIntFunction<String> partitionCount;
    private final BiFunction<LaneDefinition, Integer, LaneWorker> workerFactory;
    private final long stopTimeoutMs;
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private final Map<String, LaneStatus> problems = new ConcurrentHashMap<>();

    /**
     * @param partitionCount topic to partition count, -1 when the topic doesn't exist
     * @param workerFactory  builds the worker for thread {@code n} of a lane
     */
    public LaneManager(TopicLaneStore lanes, BundleHolder bundles, ToIntFunction<String> partitionCount,
                       BiFunction<LaneDefinition, Integer, LaneWorker> workerFactory, long stopTimeoutMs) {
        this.lanes = lanes;
        this.bundles = bundles;
        this.partitionCount = partitionCount;
        this.workerFactory = workerFactory;
        this.stopTimeoutMs = stopTimeoutMs;
    }

    public synchronized void refresh() {
        List<StoredLane> stored = lanes.list();
        Set<String> seen = new HashSet<>();
        BundleHolder.Snapshot bundle = bundles.current();
        for (StoredLane s : stored) {
            LaneDefinition d = s.definition();
            seen.add(d.laneId());
            if (!d.enabled()) {
                stopLane(d.laneId(), "disabled");
                problems.put(d.laneId(), status(s, LaneState.STOPPED, "disabled", 0));
                continue;
            }
            if (!bundle.hasAdapter(d.topic())) {
                stopLane(d.laneId(), "no adapter");
                problems.put(d.laneId(), status(s, LaneState.ERROR, "no adapter for topic " + d.topic()
                        + " in config bundle v" + bundle.version() + "; publish one with platform-tools config publish", 0));
                continue;
            }
            int partitions;
            try {
                partitions = partitionCount.applyAsInt(d.topic());
            } catch (RuntimeException e) {
                problems.put(d.laneId(), status(s, LaneState.ERROR, e.getMessage(), threads(d.laneId())));
                continue; // keep whatever is running: Kafka may be briefly unreachable
            }
            if (partitions < 0) {
                stopLane(d.laneId(), "topic missing");
                problems.put(d.laneId(), status(s, LaneState.ERROR, "topic " + d.topic() + " not found", 0));
                continue;
            }
            int threads = Math.max(1, Math.min(d.consumers(), partitions));
            Running r = running.get(d.laneId());
            if (r != null && r.lane.revision() == s.revision() && r.threads.size() == threads && r.alive()) {
                problems.remove(d.laneId());
                continue;
            }
            if (r != null) {
                stopLane(d.laneId(), r.lane.revision() != s.revision() ? "revision " + s.revision() : "thread count change");
            }
            start(s, threads);
            problems.remove(d.laneId());
        }
        for (String laneId : new ArrayList<>(running.keySet())) {
            if (!seen.contains(laneId)) {
                stopLane(laneId, "removed");
            }
        }
    }

    private void start(StoredLane s, int threads) {
        LaneDefinition d = s.definition();
        List<LaneWorker> workers = new ArrayList<>();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            LaneWorker w = workerFactory.apply(d, i);
            Thread t = new Thread(w, "lane-" + d.laneId() + "-" + i);
            t.setDaemon(false);
            workers.add(w);
            ts.add(t);
        }
        running.put(d.laneId(), new Running(s, workers, ts));
        ts.forEach(Thread::start);
        LOG.info("Lane {} started: topic {}, {} mode, {} thread(s), revision {}", d.laneId(), d.topic(), d.mode(),
                threads, s.revision());
    }

    private void stopLane(String laneId, String why) {
        Running r = running.remove(laneId);
        if (r != null) {
            r.stop(stopTimeoutMs);
            LOG.info("Lane {} stopped ({})", laneId, why);
        }
    }

    public synchronized void stopAll() {
        new ArrayList<>(running.keySet()).forEach(id -> stopLane(id, "shutdown"));
    }

    /** Current state of every lane known on this instance. */
    public List<LaneStatus> statuses() {
        List<LaneStatus> out = new ArrayList<>(problems.values());
        running.forEach((id, r) -> {
            if (problems.containsKey(id)) {
                return;
            }
            LaneState state = LaneState.RUNNING;
            String detail = null;
            for (LaneWorker w : r.workers) {
                if (w.state() == LaneState.ERROR || (w.state() == LaneState.BACKING_OFF && state != LaneState.ERROR)) {
                    state = w.state();
                    detail = w.detail();
                }
            }
            if (!r.alive() && state == LaneState.RUNNING) {
                state = LaneState.STOPPED;
                detail = "threads exited";
            }
            out.add(status(r.lane, state, detail, r.threads.size()));
        });
        out.sort(Comparator.comparing(LaneStatus::laneId));
        return out;
    }

    private int threads(String laneId) {
        Running r = running.get(laneId);
        return r == null ? 0 : r.threads.size();
    }

    private static LaneStatus status(StoredLane s, LaneState state, String detail, int threads) {
        LaneDefinition d = s.definition();
        return new LaneStatus(d.laneId(), d.topic(), d.mode() == null ? null : d.mode().name(), state, detail, threads,
                s.revision());
    }
}

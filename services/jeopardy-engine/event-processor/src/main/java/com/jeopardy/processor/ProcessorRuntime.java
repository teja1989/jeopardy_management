package com.jeopardy.processor;

import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engine.store.ProcessRegistryStore;
import com.jeopardy.engine.store.SchemaManager;
import com.jeopardy.engine.store.archive.ArchiveProgressStore;
import com.jeopardy.engine.store.lanes.LaneStatsStore;
import com.jeopardy.engine.store.lanes.TopicLaneStore;
import com.jeopardy.processor.archive.ArchiveCatchUpWorker;
import com.jeopardy.processor.archive.ClickHouseRawEvents;
import com.jeopardy.processor.archive.RawArchiveWriter;
import com.jeopardy.processor.config.ProcessorProperties;
import com.jeopardy.processor.lane.KafkaSupport;
import com.jeopardy.processor.lane.LaneManager;
import com.jeopardy.processor.lane.LaneWorker;
import com.jeopardy.processor.ops.ProcessorMetrics;
import com.jeopardy.processor.pipeline.ArchiveSink;
import com.jeopardy.processor.pipeline.BatchProcessor;
import com.jeopardy.processor.pipeline.BundleHolder;
import com.jeopardy.processor.pipeline.JourneyKeyResolver;
import com.jeopardy.processor.pipeline.KafkaCanonicalPublisher;
import com.jeopardy.processor.retry.CorrelationRetryWorker;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wires and runs the event processor without depending on Spring, so integration tests run the real thing: the
 * journey path (lanes), the correlation retry worker, the archive writer and the archive catch-up worker.
 */
public final class ProcessorRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessorRuntime.class);

    private final ProcessorProperties props;
    private final Clock clock;
    private final ProcessorMetrics metrics;
    private final MongoClient mongoClient;
    private final MongoDatabase db;
    private final KafkaSupport kafka;
    private final Admin admin;
    private final Producer<String, String> producer;
    private final BundleHolder bundles;
    private final TopicLaneStore lanes;
    private final LaneManager laneManager;
    private final CorrelationRetryWorker retryWorker;
    private final RawArchiveWriter archiveWriter;
    private final ArchiveCatchUpWorker catchUpWorker;
    private final ClickHouseRawEvents clickhouse;
    private final ArchiveProgressStore archiveProgress;
    private final ScheduledExecutorService scheduler;
    private Thread writerThread;
    private volatile boolean started;

    public ProcessorRuntime(ProcessorProperties props, Properties kafkaBase, ProcessorMetrics metrics, Clock clock,
                            LaneWorker.CommitHook commitHook) {
        this.props = props;
        this.clock = clock;
        this.metrics = metrics;
        this.mongoClient = com.jeopardy.engine.store.MongoClientFactory.create(props.mongo().uri(),
                new io.micrometer.core.instrument.binder.mongodb.MongoMetricsCommandListener(metrics.registry()),
                new io.micrometer.core.instrument.binder.mongodb.MongoMetricsConnectionPoolListener(metrics.registry()));
        this.db = mongoClient.getDatabase(props.mongo().database());
        new SchemaManager().apply(db); // FR-033: collections, indexes and validators before anything runs

        ProcessRegistryStore registry = new ProcessRegistryStore(db);
        DeadLetterStore deadLetters = new DeadLetterStore(db);
        LaneStatsStore stats = new LaneStatsStore(db);
        this.archiveProgress = new ArchiveProgressStore(db);
        this.lanes = new TopicLaneStore(db);
        this.bundles = new BundleHolder(new ConfigStore(db));

        Properties base = new Properties();
        base.putAll(kafkaBase);
        base.put("bootstrap.servers", props.kafka().bootstrapServers());
        this.kafka = new KafkaSupport(base, props.kafka().groupPrefix());
        this.admin = Admin.create(kafka.admin(props.instanceId() + "-admin"));
        this.producer = new KafkaProducer<>(kafka.producer(props.instanceId() + "-publisher"));
        KafkaCanonicalPublisher publisher = new KafkaCanonicalPublisher(producer, props.kafka().journeyTopic(),
                props.kafka().ackTimeout());

        ProcessorProperties.Correlation c = props.correlation();
        JourneyKeyResolver resolver = new JourneyKeyResolver(registry, c.maxDepth(), c.cacheSize(), c.cacheTtl());
        this.retryWorker = new CorrelationRetryWorker(deadLetters, registry, resolver, publisher, metrics, clock,
                c.lease().toMillis(), c.batchSize());

        ProcessorProperties.Archive a = props.archive();
        if (a.enabled()) {
            this.clickhouse = new ClickHouseRawEvents(a.url(), a.username(), a.password(), a.database(), a.timeout());
            this.archiveWriter = new RawArchiveWriter(a.queueBatches(), clickhouse, archiveProgress, metrics, clock,
                    a.coolDown());
            AtomicInteger catchUpClients = new AtomicInteger();
            this.catchUpWorker = new ArchiveCatchUpWorker(archiveProgress, lanes, bundles, clickhouse,
                    () -> new KafkaConsumer<>(kafka.groupless(props.instanceId() + "-catchup-" + catchUpClients.incrementAndGet(),
                            64 * 1024 * 1024)),
                    group -> KafkaSupport.committed(admin, group), kafka::groupId, metrics, clock,
                    props.instanceId(), a.quietPeriod(), a.gapLease().toMillis(), a.chunkRows(), a.maxGapsPerRun());
        } else {
            this.clickhouse = null;
            this.archiveWriter = null;
            this.catchUpWorker = null;
        }
        ArchiveSink sink = archiveWriter == null ? ArchiveSink.NONE : archiveWriter;
        BatchProcessor.Context ctx = new BatchProcessor.Context(resolver, registry, deadLetters, stats, archiveProgress,
                publisher, bundles, metrics, clock, props.maxCanonicalBytes(),
                new com.jeopardy.engine.store.engine.ActivityStore(db), new com.jeopardy.engine.store.lanes.FlowStatsStore(db));
        this.laneManager = new LaneManager(lanes, bundles, topic -> KafkaSupport.partitionCount(admin, topic),
                (lane, n) -> new LaneWorker(lane,
                        () -> new KafkaConsumer<>(kafka.consumer(lane, props.instanceId() + "-" + lane.laneId() + "-" + n)),
                        new BatchProcessor(ctx), sink, metrics, commitHook),
                60_000);
        this.scheduler = Executors.newScheduledThreadPool(3, r -> {
            Thread t = new Thread(r, "processor-scheduler");
            t.setDaemon(true);
            return t;
        });
        metrics.gauge("jeopardy.archive.gaps.open", archiveProgress, s -> {
            try {
                return s.openGapCount();
            } catch (RuntimeException e) {
                return Double.NaN;
            }
        });
    }

    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        bundles.refresh();
        if (archiveWriter != null) {
            writerThread = new Thread(archiveWriter, "raw-archive-writer");
            writerThread.start();
        }
        scheduler.scheduleWithFixedDelay(guard("bundle refresh", bundles::refresh),
                props.bundleRefresh().toMillis(), props.bundleRefresh().toMillis(), TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(guard("lane refresh", laneManager::refresh), 0,
                props.laneRefresh().toMillis(), TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(guard("correlation retry", retryWorker::runOnce),
                props.correlation().interval().toMillis(), props.correlation().interval().toMillis(), TimeUnit.MILLISECONDS);
        if (catchUpWorker != null) {
            scheduler.scheduleWithFixedDelay(guard("archive catch-up", catchUpWorker::runOnce),
                    props.archive().catchUpInterval().toMillis(), props.archive().catchUpInterval().toMillis(),
                    TimeUnit.MILLISECONDS);
        }
        LOG.info("Event processor {} started: publishing to {}, archive {}", props.instanceId(),
                props.kafka().journeyTopic(), archiveWriter == null ? "off" : "on");
    }

    /** A scheduled task that logs and survives failures (MongoDB or Kafka briefly unavailable). */
    private static Runnable guard(String name, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.warn("{} failed, will run again: {}", name, e.getMessage());
            }
        };
    }

    @Override
    public synchronized void close() {
        if (!started) {
            closeClients();
            return;
        }
        started = false;
        scheduler.shutdownNow();
        laneManager.stopAll();
        if (archiveWriter != null) {
            archiveWriter.stop();
            try {
                writerThread.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeClients();
        LOG.info("Event processor {} stopped", props.instanceId());
    }

    private void closeClients() {
        producer.close(java.time.Duration.ofSeconds(10));
        admin.close(java.time.Duration.ofSeconds(10));
        mongoClient.close();
    }

    public boolean isRunning() {
        return started;
    }

    public LaneManager lanes() {
        return laneManager;
    }

    public BundleHolder bundles() {
        return bundles;
    }

    public RawArchiveWriter archiveWriter() {
        return archiveWriter;
    }

    public ArchiveCatchUpWorker catchUp() {
        return catchUpWorker;
    }

    public CorrelationRetryWorker retryWorker() {
        return retryWorker;
    }

    public ArchiveProgressStore archiveProgress() {
        return archiveProgress;
    }

    public ClickHouseRawEvents clickhouse() {
        return clickhouse;
    }

    public MongoDatabase database() {
        return db;
    }

    public Admin admin() {
        return admin;
    }
}

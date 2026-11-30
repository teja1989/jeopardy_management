package com.jeopardy.engineapp;

import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engine.store.JourneyUnitOfWork;
import com.jeopardy.engine.store.OutboxStore;
import com.jeopardy.engine.store.SchemaManager;
import com.jeopardy.engine.store.StoreCodec;
import com.jeopardy.engine.store.TimerStore;
import com.jeopardy.engine.store.engine.CaseStore;
import com.jeopardy.engine.store.engine.EntityViewStore;
import com.jeopardy.engine.store.engine.FalloutStore;
import com.jeopardy.engine.store.engine.RoutingTable;
import com.jeopardy.engine.store.engine.WatermarkStore;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engineapp.config.EngineProperties;
import com.jeopardy.engineapp.consume.EngineHandle;
import com.jeopardy.engineapp.consume.JourneyConsumer;
import com.jeopardy.engineapp.consume.Publications;
import com.jeopardy.engineapp.ops.EngineMetrics;
import com.jeopardy.engineapp.outbox.OutboxRelay;
import com.jeopardy.engineapp.retry.ProcessingRetryWorker;
import com.jeopardy.engineapp.time.TimerScheduler;
import com.jeopardy.engineapp.time.WatermarkTracker;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Wires and runs the journey engine without Spring, so integration tests run the real thing: the journey consumers,
 * the timer scheduler, the outbox relay and the PROCESSING retry worker (spec 004).
 */
public final class EngineRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(EngineRuntime.class);

    private final EngineProperties props;
    private final Clock clock;
    private final EngineMetrics metrics;
    private final MongoClient mongoClient;
    private final MongoDatabase db;
    private final Properties kafkaBase;
    private final Admin admin;
    private final Producer<String, String> producer;
    private final Publications publications;
    private final List<JourneyUnitOfWork.SideEffect> sideEffects;
    private final WatermarkTracker watermark;
    private final TimerScheduler timerScheduler;
    private final OutboxRelay relay;
    private final ProcessingRetryWorker retryWorker;
    private final com.jeopardy.engineapp.replay.ReplayWorker replayWorker;
    private final OutboxStore outbox;
    private final com.jeopardy.engineapp.analytics.AnalyticsWriter analyticsWriter;
    private final ScheduledExecutorService scheduler;
    private final List<JourneyConsumer> consumers = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private volatile RoutingTable routing;
    private volatile boolean started;

    public EngineRuntime(EngineProperties props, Properties kafkaTls, EngineMetrics metrics, Clock clock) {
        this.props = props;
        this.clock = clock;
        this.metrics = metrics;
        this.mongoClient = com.jeopardy.engine.store.MongoClientFactory.create(props.mongo().uri(),
                new io.micrometer.core.instrument.binder.mongodb.MongoMetricsCommandListener(metrics.registry()),
                new io.micrometer.core.instrument.binder.mongodb.MongoMetricsConnectionPoolListener(metrics.registry()));
        this.db = mongoClient.getDatabase(props.mongo().database());
        new SchemaManager().apply(db); // FR-043

        this.kafkaBase = new Properties();
        kafkaBase.putAll(kafkaTls);
        kafkaBase.put("bootstrap.servers", props.kafka().bootstrapServers());
        Properties adminProps = copy();
        adminProps.put("client.id", props.instanceId() + "-admin");
        this.admin = Admin.create(adminProps);
        this.producer = new KafkaProducer<>(producerProps());

        this.publications = new Publications(new ConfigStore(db));
        this.outbox = new OutboxStore(db);
        this.routing = RoutingTable.empty(props.routing().defaultTeam());
        FalloutStore fallouts = new FalloutStore(db, () -> routing);
        CaseStore cases = new CaseStore(db);
        List<JourneyUnitOfWork.SideEffect> effects = new ArrayList<>();
        effects.add((s, journeyKey, result, now) -> fallouts.apply(s, journeyKey, result.mutations(), now));
        effects.add((s, journeyKey, result, now) -> cases.apply(s, journeyKey, result.mutations(), now));
        effects.add(new EntityViewStore(db)); // spec 005: the console's read model, in the same transaction
        if (props.analytics().enabled()) {
            com.mongodb.client.MongoCollection<org.bson.Document> falloutDocs = db.getCollection(FalloutStore.COLLECTION);
            effects.add((s, journeyKey, result, now) -> {
                for (EntityMutation m : result.mutations()) {
                    if (m.isEmitTelemetry() || m.isHasFalloutUpdate()) {
                        org.bson.Document payload = StoreCodec.toDocument(m);
                        if (m.isHasFalloutUpdate() && m.getFalloutId() != null) {
                            // the routed team, written by the fallout side effect just before (same transaction)
                            org.bson.Document f = falloutDocs.find(s, com.mongodb.client.model.Filters.eq("_id",
                                    FalloutStore.id(journeyKey, m.getEntityKey(), m.getFalloutId()))).first();
                            if (f != null && f.getString("team") != null) {
                                payload.append("routedTeam", f.getString("team"));
                            }
                        }
                        outbox.add(s, OutboxStore.TYPE_ANALYTICS, journeyKey, payload, now);
                    }
                }
            });
        }
        this.sideEffects = List.copyOf(effects);

        WatermarkStore watermarks = new WatermarkStore(db);
        this.watermark = new WatermarkTracker(watermarks, props.kafka().journeyTopic(),
                new WatermarkStore.Rules(props.watermark().allowedLateness().toMillis(), props.watermark().idleTimeout().toMillis()),
                () -> partitionCount(props.kafka().journeyTopic()), clock);
        this.timerScheduler = new TimerScheduler(watermark, new TimerStore(db), newEngine(), metrics, clock,
                props.instanceId(), props.timers().lease().toMillis(), props.timers().batchSize());
        this.relay = new OutboxRelay(outbox, producer, props.kafka().notificationsTopic(), props.kafka().journeyTopic(),
                metrics, clock, props.instanceId(), props.relay().lease().toMillis(), props.relay().batchSize(),
                props.kafka().ackTimeout());
        com.jeopardy.engine.store.replay.ReplayApplier replayApplier = new com.jeopardy.engine.store.replay.ReplayApplier(
                mongoClient, db, () -> new ConfigStore(db).buildRegistry(), fallouts, Duration.ofDays(90));
        this.replayWorker = new com.jeopardy.engineapp.replay.ReplayWorker(db, replayApplier, () -> {
            WatermarkStore.Global g = watermark.last();
            return g == null || g.watermarkMs() == Long.MIN_VALUE ? clock.millis() - props.watermark().allowedLateness().toMillis()
                    : g.watermarkMs();
        }, clock, props.instanceId(), Duration.ofMinutes(2).toMillis(), props.staleAlertThreshold().toMillis());
        this.retryWorker = new ProcessingRetryWorker(new DeadLetterStore(db), newEngine(), metrics, clock,
                props.retry().lease().toMillis(), props.retry().batchSize());

        EngineProperties.Analytics a = props.analytics();
        this.analyticsWriter = a.enabled() && a.writerEnabled()
                ? new com.jeopardy.engineapp.analytics.AnalyticsWriter(outbox,
                        new com.jeopardy.engine.store.analytics.ClickHouseHttp(a.url(), a.username(), a.password(), a.database(),
                                Duration.ofSeconds(10)), metrics, clock, props.instanceId(), a.lease().toMillis(), a.batchSize(),
                        db.getCollection("analytics_rebuild_hours"), a.database())
                : null;

        for (int i = 0; i < props.consumers(); i++) {
            int n = i;
            JourneyConsumer.Context ctx = new JourneyConsumer.Context(props.kafka().journeyTopic(),
                    props.instanceId() + "-" + n, newEngine(), new DeadLetterStore(db), watermarks, metrics, clock,
                    props.retry().window(), props.watermark().heartbeat());
            consumers.add(new JourneyConsumer(ctx, () -> new KafkaConsumer<>(consumerProps(props.instanceId() + "-journey-" + n))));
        }
        this.scheduler = Executors.newScheduledThreadPool(4, r -> {
            Thread t = new Thread(r, "engine-scheduler");
            t.setDaemon(true);
            return t;
        });
        metrics.gauge("jeopardy.engine.watermark.lag.ms", watermark, WatermarkTracker::lagMs);
        for (String type : List.of(OutboxStore.TYPE_MUTATION, OutboxStore.TYPE_CROSS_ORDER_SIGNAL, OutboxStore.TYPE_ANALYTICS,
                OutboxStore.TYPE_ANALYTICS_REPLACE)) {
            metrics.gauge("jeopardy.engine.outbox.unsent", "type", type, outbox, o -> {
                try {
                    return o.unsentCount(type);
                } catch (RuntimeException e) {
                    return Double.NaN;
                }
            });
        }
    }

    private EngineHandle newEngine() {
        return new EngineHandle(publications, mongoClient, db, props.staleAlertThreshold().toMillis(), sideEffects);
    }

    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        publications.refresh();
        refreshRouting();
        for (int i = 0; i < consumers.size(); i++) {
            Thread t = new Thread(consumers.get(i), "journey-consumer-" + i);
            threads.add(t);
            t.start();
        }
        schedule("config refresh", publications::refresh, props.bundleRefresh());
        schedule("routing refresh", this::refreshRouting, props.routing().refresh());
        schedule("timer scheduler", timerScheduler::runOnce, props.timers().interval());
        schedule("outbox relay", relay::runOnce, props.relay().interval());
        schedule("processing retry", retryWorker::runOnce, props.retry().interval());
        schedule("replay", () -> {
            while (replayWorker.runOnce()) {
                // drain waiting jobs one at a time
            }
        }, Duration.ofSeconds(5));
        if (analyticsWriter != null) {
            schedule("analytics writer", analyticsWriter::runOnce, props.analytics().interval());
        }
        LOG.info("Journey engine {} started: {} consumers on {}, notifications to {}", props.instanceId(),
                consumers.size(), props.kafka().journeyTopic(), props.kafka().notificationsTopic());
    }

    private void schedule(String name, Runnable task, Duration every) {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.warn("{} failed, will run again: {}", name, e.getMessage());
            }
        }, 0, every.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void refreshRouting() {
        routing = RoutingTable.load(db, props.routing().defaultTeam());
    }

    @Override
    public synchronized void close() {
        if (started) {
            started = false;
            scheduler.shutdownNow();
            consumers.forEach(JourneyConsumer::stop);
            for (Thread t : threads) {
                try {
                    t.join(15_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                scheduler.awaitTermination(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        producer.close(Duration.ofSeconds(10));
        admin.close(Duration.ofSeconds(10));
        mongoClient.close();
        LOG.info("Journey engine {} stopped", props.instanceId());
    }

    private int partitionCount(String topic) {
        try {
            Map<String, TopicDescription> d = admin.describeTopics(List.of(topic)).allTopicNames().get(15, TimeUnit.SECONDS);
            return d.get(topic).partitions().size();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.warn("Could not read the partition count of {}: {}", topic, e.toString());
            return -1;
        }
    }

    private Properties consumerProps(String clientId) {
        Properties p = copy();
        p.put(ConsumerConfig.GROUP_ID_CONFIG, props.kafka().groupId());
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, clientId);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, Integer.toString(props.maxPollRecords()));
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        return p;
    }

    private Properties producerProps() {
        Properties p = copy();
        p.put(ProducerConfig.CLIENT_ID_CONFIG, props.instanceId() + "-relay");
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "zstd");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "5");
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "60000");
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        return p;
    }

    private Properties copy() {
        Properties p = new Properties();
        p.putAll(kafkaBase);
        return p;
    }

    public boolean isRunning() {
        return started;
    }

    public MongoDatabase database() {
        return db;
    }

    public Admin admin() {
        return admin;
    }

    public List<JourneyConsumer> consumers() {
        return List.copyOf(consumers);
    }

    public WatermarkTracker watermark() {
        return watermark;
    }

    public TimerScheduler timers() {
        return timerScheduler;
    }

    public com.jeopardy.engineapp.analytics.AnalyticsWriter analyticsWriter() {
        return analyticsWriter;
    }

    public OutboxRelay relay() {
        return relay;
    }
}

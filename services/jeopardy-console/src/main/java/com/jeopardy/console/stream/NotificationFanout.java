package com.jeopardy.console.stream;

import com.jeopardy.console.common.ConsoleKafka;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Feeds the SSE hub from {@code jeopardy.notifications.v1} (spec 005, FR-030). Every console instance reads every
 * partition with no consumer group, starting at the end: live updates are only for browsers connected now, and
 * scaling the console never leaves orphan groups behind (ADR-016).
 */
@Component
public class NotificationFanout implements SmartLifecycle, Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(NotificationFanout.class);

    private final ConsoleKafka kafka;
    private final NotificationParser parser;
    private volatile boolean running;
    private volatile KafkaConsumer<String, String> consumer;
    private Thread thread;

    public NotificationFanout(ConsoleKafka kafka, NotificationParser parser) {
        this.kafka = kafka;
        this.parser = parser;
    }

    @Override
    public void run() {
        while (running) {
            try (KafkaConsumer<String, String> c = new KafkaConsumer<>(kafka.groupless("console-fanout"))) {
                consumer = c;
                List<TopicPartition> partitions = c.partitionsFor(kafka.notificationsTopic(), Duration.ofSeconds(30)).stream()
                        .map(p -> new TopicPartition(p.topic(), p.partition())).toList();
                c.assign(partitions);
                c.seekToEnd(partitions);
                LOG.info("Live updates: reading {} partitions of {} without a consumer group", partitions.size(),
                        kafka.notificationsTopic());
                while (running) {
                    for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(500))) {
                        parser.handleMessage(r.value(), false, kafka.notificationsTopic());
                    }
                }
            } catch (WakeupException e) {
                return;
            } catch (RuntimeException e) {
                if (!running) {
                    return;
                }
                LOG.warn("Live update reader failed, restarting in 5 s: {}", e.toString());
                sleep();
            }
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void start() {
        if (!kafka.enabled() || running) {
            return;
        }
        running = true;
        thread = new Thread(this, "notification-fanout");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public synchronized void stop() {
        running = false;
        KafkaConsumer<String, String> c = consumer;
        if (c != null) {
            c.wakeup();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}

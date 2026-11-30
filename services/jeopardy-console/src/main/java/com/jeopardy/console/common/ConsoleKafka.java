package com.jeopardy.console.common;

import com.jeopardy.common.kafka.KafkaTlsSettings;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Properties;
import java.util.UUID;

/** Kafka settings for the console's two readers of {@code jeopardy.notifications.v1}; TLS from the shared library. */
@Component
public class ConsoleKafka {

    private static final Logger LOG = LoggerFactory.getLogger(ConsoleKafka.class);

    private final Properties base = new Properties();
    private final String notificationsTopic;
    private final boolean enabled;
    private final String instanceId;

    public ConsoleKafka(Environment env,
                        @Value("${jeopardy.console.kafka.bootstrap-servers}") String bootstrap,
                        @Value("${jeopardy.console.kafka.notifications-topic:jeopardy.notifications.v1}") String topic,
                        @Value("${jeopardy.console.kafka.enabled:true}") boolean enabled,
                        @Value("${jeopardy.console.instance-id:local}") String instanceId) {
        KafkaTlsSettings tls = KafkaTlsSettings.resolve(KafkaTlsSettings.FALLBACK_PREFIX, env::getProperty);
        LOG.info("Kafka TLS: {}", tls.describe());
        base.putAll(tls.properties());
        base.put("bootstrap.servers", bootstrap);
        this.notificationsTopic = topic;
        this.enabled = enabled;
        this.instanceId = instanceId;
    }

    public String notificationsTopic() {
        return notificationsTopic;
    }

    public boolean enabled() {
        return enabled;
    }

    /** No group: assign + seek, nothing committed. */
    public Properties groupless(String purpose) {
        Properties p = strings(purpose);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        return p;
    }

    /** A shared group; offsets committed by the caller. New groups start at the end (no historic alerts). */
    public Properties grouped(String groupId, String purpose) {
        Properties p = strings(purpose);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        return p;
    }

    private Properties strings(String purpose) {
        Properties p = new Properties();
        p.putAll(base);
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, purpose + "-" + instanceId + "-" + UUID.randomUUID().toString().substring(0, 6));
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        return p;
    }
}

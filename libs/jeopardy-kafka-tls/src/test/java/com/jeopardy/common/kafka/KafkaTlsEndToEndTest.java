package com.jeopardy.common.kafka;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.EmbeddedKafkaZKBroker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real TLS end to end with the shared settings every app uses: a broker that only speaks SSL, like AWS MSK's TLS
 * listener. Moved here from the removed jeopardy-api (spec 005, FR-066), so it now tests the library the v2 apps use.
 */
class KafkaTlsEndToEndTest {

    private static final String PW = "changeit-test";
    private static final String TOPIC = "jeopardy.tls.check";

    @TempDir
    static Path dir;
    static Path truststore;
    static String brokerPem;
    static EmbeddedKafkaBroker broker;

    @BeforeAll
    static void startTlsOnlyBroker() throws Exception {
        Path keystore = dir.resolve("broker.p12");
        keytool("-genkeypair", "-alias", "broker", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-keystore", keystore.toString(), "-storetype", "PKCS12", "-storepass", PW);
        Path cert = dir.resolve("broker.pem");
        keytool("-exportcert", "-rfc", "-alias", "broker", "-keystore", keystore.toString(), "-storepass", PW,
                "-file", cert.toString());
        brokerPem = Files.readString(cert);
        truststore = dir.resolve("broker.truststore.jks");
        keytool("-importcert", "-noprompt", "-alias", "broker", "-file", cert.toString(),
                "-keystore", truststore.toString(), "-storetype", "JKS", "-storepass", PW);
        broker = new EmbeddedKafkaZKBroker(1, false, 1).brokerProperties(Map.ofEntries(
                Map.entry("listener.security.protocol.map", "PLAINTEXT:SSL"), // the embedded broker's only listener
                Map.entry("inter.broker.listener.name", "PLAINTEXT"),
                Map.entry("ssl.keystore.location", keystore.toString()),
                Map.entry("ssl.keystore.password", PW),
                Map.entry("ssl.keystore.type", "PKCS12"),
                Map.entry("ssl.truststore.location", truststore.toString()),
                Map.entry("ssl.truststore.password", PW),
                Map.entry("ssl.client.auth", "none"),
                Map.entry("auto.create.topics.enable", "true")));
        broker.afterPropertiesSet();
    }

    @AfterAll
    static void stop() {
        if (broker != null) {
            broker.destroy();
        }
    }

    @Test
    @DisplayName("001/SC-005 PEM text only (as from Vault on Cloud Foundry): produce and consume over TLS")
    void pemTextOnly() throws Exception {
        // CRLF line endings, as a secret pasted on Windows may have
        Map<String, String> env = Map.of("KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", brokerPem.replace("\n", "\r\n"));
        Properties tls = KafkaTlsSettings.resolve("KAFKA_", env::get).properties();
        try (KafkaProducer<String, String> p = new KafkaProducer<>(client(tls, true))) {
            p.send(new ProducerRecord<>(TOPIC, "order-pem", "{\"pem\":true}")).get(30, TimeUnit.SECONDS);
        }
        Properties c = client(tls, false);
        c.put("group.id", "tls-pem-check");
        c.put("auto.offset.reset", "earliest");
        List<String> values = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(c)) {
            consumer.subscribe(List.of(TOPIC));
            long deadline = System.currentTimeMillis() + 30_000;
            while (!values.contains("{\"pem\":true}") && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    values.add(r.value());
                }
            }
        }
        assertThat(values).contains("{\"pem\":true}");
        assertThat(tls.getProperty("ssl.endpoint.identification.algorithm")).isEqualTo("https");
    }

    @Test
    @DisplayName("a plaintext client and a client that does not trust the broker certificate are both refused")
    void plaintextAndUntrustedRefused() {
        Properties plaintext = KafkaTlsSettings.resolve("KAFKA_", Map.<String, String>of()::get).properties();
        Properties untrusted = KafkaTlsSettings.resolve("KAFKA_", Map.of("KAFKA_SECURITY_PROTOCOL", "SSL")::get).properties();
        for (Properties tls : List.of(plaintext, untrusted)) {
            Properties p = client(tls, true);
            p.put("max.block.ms", "5000");
            p.put("delivery.timeout.ms", "6000");
            p.put("request.timeout.ms", "5000");
            try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
                assertThatThrownBy(() -> producer.send(new ProducerRecord<>(TOPIC, "k", "v")).get(20, TimeUnit.SECONDS))
                        .isInstanceOf(Exception.class);
            }
        }
    }

    private static Properties client(Properties tls, boolean producer) {
        Properties p = new Properties();
        p.putAll(tls);
        p.put("bootstrap.servers", broker.getBrokersAsString());
        if (producer) {
            p.put("key.serializer", StringSerializer.class.getName());
            p.put("value.serializer", StringSerializer.class.getName());
        } else {
            p.put("key.deserializer", StringDeserializer.class.getName());
            p.put("value.deserializer", StringDeserializer.class.getName());
        }
        return p;
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(proc.getInputStream().readAllBytes());
        if (!proc.waitFor(60, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + out);
        }
    }
}

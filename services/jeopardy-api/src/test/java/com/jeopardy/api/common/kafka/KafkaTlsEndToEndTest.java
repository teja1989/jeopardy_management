package com.jeopardy.api.common.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.EmbeddedKafkaZKBroker;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real TLS, end to end: an embedded broker that only speaks SSL (like AWS MSK's TLS listener), and the API's
 * Spring Boot Kafka clients configured purely through {@code KAFKA_*} variables.
 *
 * <p>Proves: the truststore path works for producer and consumer; without the right CA the handshake is refused;
 * plaintext clients cannot connect; producer, consumer and admin all get TLS with hostname verification, and a yml
 * override cannot turn either off.
 */
class KafkaTlsEndToEndTest {

    private static final String PW = "changeit-test";
    private static final String TOPIC = "jeopardy.tls.check";

    @TempDir
    static Path dir;
    static Path brokerKeystore;
    static Path truststore;
    static Path brokerCertPem;
    static EmbeddedKafkaBroker broker;

    @BeforeAll
    static void startTlsOnlyBroker() throws Exception {
        brokerKeystore = dir.resolve("broker.p12");
        keytool("-genkeypair", "-alias", "broker", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-keystore", brokerKeystore.toString(), "-storetype", "PKCS12", "-storepass", PW);
        Path cert = dir.resolve("broker.pem");
        brokerCertPem = cert;
        keytool("-exportcert", "-rfc", "-alias", "broker", "-keystore", brokerKeystore.toString(),
                "-storepass", PW, "-file", cert.toString());
        truststore = dir.resolve("client.truststore.jks");
        keytool("-importcert", "-noprompt", "-alias", "broker", "-file", cert.toString(),
                "-keystore", truststore.toString(), "-storetype", "JKS", "-storepass", PW);

        // No topics here: the embedded broker would create them with a plaintext admin client. The topic is
        // auto-created on first produce instead.
        broker = new EmbeddedKafkaZKBroker(1, false, 1)
                .brokerProperties(Map.ofEntries(
                        // The broker's only listener is named PLAINTEXT by the embedded broker; map it to SSL.
                        Map.entry("listener.security.protocol.map", "PLAINTEXT:SSL"),
                        Map.entry("ssl.keystore.location", brokerKeystore.toString()),
                        Map.entry("ssl.keystore.password", PW),
                        Map.entry("ssl.keystore.type", "PKCS12"),
                        Map.entry("ssl.truststore.location", truststore.toString()),
                        Map.entry("ssl.truststore.password", PW),
                        Map.entry("ssl.client.auth", "none"),
                        Map.entry("auto.create.topics.enable", "true"),
                        // Broker-to-broker traffic must also use the (SSL) listener, not the plaintext default.
                        Map.entry("inter.broker.listener.name", "PLAINTEXT")));
        broker.afterPropertiesSet();
    }

    @AfterAll
    static void stopBroker() {
        if (broker != null) {
            broker.destroy();
        }
    }

    @Test
    void producerAndConsumerWorkOverTlsWithTheTruststore() {
        runner().withPropertyValues(
                        "KAFKA_SECURITY_PROTOCOL=SSL",
                        "KAFKA_SSL_TRUSTSTORE_LOCATION=" + truststore,
                        "KAFKA_SSL_TRUSTSTORE_PASSWORD=" + PW)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    @SuppressWarnings("unchecked")
                    KafkaTemplate<String, String> template = ctx.getBean(KafkaTemplate.class);
                    template.send(TOPIC, "order-1", "{\"ok\":true}").get(30, TimeUnit.SECONDS);

                    @SuppressWarnings("unchecked")
                    ConsumerFactory<String, String> cf = ctx.getBean(ConsumerFactory.class);
                    try (Consumer<String, String> consumer = cf.createConsumer("tls-check", "c")) {
                        consumer.subscribe(List.of(TOPIC));
                        List<String> values = new ArrayList<>();
                        long deadline = System.currentTimeMillis() + 30_000;
                        while (values.isEmpty() && System.currentTimeMillis() < deadline) {
                            ConsumerRecords<String, String> recs = consumer.poll(Duration.ofMillis(500));
                            for (ConsumerRecord<String, String> r : recs) {
                                values.add(r.value());
                            }
                        }
                        assertThat(values).contains("{\"ok\":true}");
                    }
                });
    }

    @Test
    @org.junit.jupiter.api.DisplayName("001/SC-005 PEM text only (as from Vault on Cloud Foundry): produce and consume over TLS")
    void producerAndConsumerWorkOverTlsWithPemTextOnly() throws Exception {
        String pem = java.nio.file.Files.readString(brokerCertPem).replace("\n", "\r\n");
        runner().withPropertyValues("KAFKA_SECURITY_PROTOCOL=SSL")
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.MapPropertySource("vault-like",
                                java.util.Map.of("KAFKA_SSL_TRUSTSTORE_CERTIFICATES", pem))))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    @SuppressWarnings("unchecked")
                    KafkaTemplate<String, String> template = ctx.getBean(KafkaTemplate.class);
                    template.send(TOPIC, "order-pem", "{\"pem\":true}").get(30, TimeUnit.SECONDS);
                    @SuppressWarnings("unchecked")
                    ConsumerFactory<String, String> cf = ctx.getBean(ConsumerFactory.class);
                    try (Consumer<String, String> consumer = cf.createConsumer("tls-pem-check", "c")) {
                        consumer.subscribe(List.of(TOPIC));
                        List<String> values = new ArrayList<>();
                        long deadline = System.currentTimeMillis() + 30_000;
                        while (!values.contains("{\"pem\":true}") && System.currentTimeMillis() < deadline) {
                            for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                                values.add(r.value());
                            }
                        }
                        assertThat(values).contains("{\"pem\":true}");
                    }
                });
    }

    @Test
    void plaintextClientCannotTalkToTheTlsBroker() {
        runner().run(ctx -> assertSendFails(ctx));
    }

    @Test
    void untrustedBrokerCertificateIsRefused() {
        // SSL but no truststore: JVM default CAs do not include this self-signed broker certificate.
        runner().withPropertyValues("KAFKA_SECURITY_PROTOCOL=SSL").run(ctx -> assertSendFails(ctx));
    }

    @Test
    void everyClientSpringBuildsGetsTlsWithHostnameVerification() {
        runner().withPropertyValues(
                        "KAFKA_SECURITY_PROTOCOL=SSL",
                        "KAFKA_SSL_TRUSTSTORE_LOCATION=" + truststore,
                        "KAFKA_SSL_TRUSTSTORE_PASSWORD=" + PW,
                        // A yml-level override must not be able to switch TLS or hostname checks off.
                        "spring.kafka.properties.security.protocol=PLAINTEXT",
                        "spring.kafka.properties.ssl.endpoint.identification.algorithm=")
                .run(ctx -> {
                    Map<String, Object> producer = ctx.getBean(ProducerFactory.class).getConfigurationProperties();
                    Map<String, Object> consumer = ctx.getBean(ConsumerFactory.class).getConfigurationProperties();
                    Map<String, Object> admin = ctx.getBean(KafkaAdmin.class).getConfigurationProperties();
                    for (Map<String, Object> cfg : List.of(producer, consumer, admin)) {
                        assertThat(cfg.get("security.protocol")).isEqualTo("SSL");
                        assertThat(cfg.get("ssl.endpoint.identification.algorithm")).isEqualTo("https");
                        assertThat(cfg.get("ssl.truststore.location")).isEqualTo(truststore.toString());
                    }
                });
    }

    @Test
    void badTruststoreMountFailsStartupNamingTheVariable() {
        runner().withPropertyValues(
                        "KAFKA_SECURITY_PROTOCOL=SSL",
                        "KAFKA_SSL_TRUSTSTORE_LOCATION=" + dir.resolve("not-mounted.jks"),
                        "KAFKA_SSL_TRUSTSTORE_PASSWORD=" + PW)
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(rootMessage(ctx.getStartupFailure()))
                            .contains("KAFKA_SSL_TRUSTSTORE_LOCATION")
                            .doesNotContain(PW);
                });
    }

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
                .withUserConfiguration(KafkaTlsConfiguration.class)
                .withPropertyValues(
                        "spring.kafka.bootstrap-servers=" + broker.getBrokersAsString(),
                        "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
                        "spring.kafka.producer.value-serializer=org.apache.kafka.common.serialization.StringSerializer",
                        "spring.kafka.producer.properties.max.block.ms=8000",
                        "spring.kafka.producer.properties.delivery.timeout.ms=10000",
                        "spring.kafka.producer.properties.request.timeout.ms=5000",
                        "spring.kafka.consumer.key-deserializer=org.apache.kafka.common.serialization.StringDeserializer",
                        "spring.kafka.consumer.value-deserializer=org.apache.kafka.common.serialization.StringDeserializer",
                        "spring.kafka.consumer.auto-offset-reset=earliest");
    }

    @SuppressWarnings("unchecked")
    private static void assertSendFails(org.springframework.context.ApplicationContext ctx) {
        KafkaTemplate<String, String> template = ctx.getBean(KafkaTemplate.class);
        assertThatThrownBy(() -> template.send(TOPIC, "k", "v").get(30, TimeUnit.SECONDS))
                .isInstanceOfAny(Exception.class);
    }

    private static String rootMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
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

package com.jeopardy.common.kafka;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KafkaTlsSettingsTest {

    private static final String TRUST_PW = "trust-secret-123";
    private static final String KEY_PW = "key-secret-456";

    @TempDir
    static Path dir;
    static Path truststoreJks;
    static Path caPem;
    static Path clientP12;

    @BeforeAll
    static void createStores() throws Exception {
        Path brokerP12 = dir.resolve("broker.p12");
        keytool("-genkeypair", "-alias", "broker", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-keystore", brokerP12.toString(), "-storetype", "PKCS12", "-storepass", KEY_PW);
        caPem = dir.resolve("msk-ca.pem");
        keytool("-exportcert", "-rfc", "-alias", "broker", "-keystore", brokerP12.toString(),
                "-storepass", KEY_PW, "-file", caPem.toString());
        truststoreJks = dir.resolve("kafka.truststore.jks");
        keytool("-importcert", "-noprompt", "-alias", "msk-ca", "-file", caPem.toString(),
                "-keystore", truststoreJks.toString(), "-storetype", "JKS", "-storepass", TRUST_PW);
        clientP12 = brokerP12;
    }

    @Test
    void defaultsToPlaintextWithNoExtraProperties() {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of()));
        assertThat(s.isTls()).isFalse();
        assertThat(s.properties()).isEmpty();
        assertThat(s.prefixUsed()).isEqualTo("KAFKA_");
    }

    @Test
    void jksTruststoreIsAcceptedByTheRealKafkaClient() {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "ssl",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString(),
                "SOURCE_KAFKA_SSL_TRUSTSTORE_PASSWORD", TRUST_PW)));

        assertThat(s.isTls()).isTrue();
        Properties p = s.properties();
        assertThat(p.getProperty("security.protocol")).isEqualTo("SSL");
        assertThat(p.getProperty("ssl.truststore.type")).isEqualTo("JKS");
        assertThat(p.getProperty("ssl.endpoint.identification.algorithm")).isEqualTo("https");
        // The Kafka client loads the truststore while it is constructed: this proves the property names and values.
        buildAndCloseConsumer(p);
    }

    @Test
    void wrongTruststorePasswordFailsInTheRealKafkaClient() {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString(),
                "SOURCE_KAFKA_SSL_TRUSTSTORE_PASSWORD", "wrong-password")));
        assertThatThrownBy(() -> buildAndCloseConsumer(s.properties())).isInstanceOf(KafkaException.class);
    }

    @Test
    void pemCertificateFileWorksWithoutAPassword() {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", caPem.toString(),
                // Ignored for PEM: Kafka rejects a password on a PEM truststore.
                "SOURCE_KAFKA_SSL_TRUSTSTORE_PASSWORD", TRUST_PW)));
        Properties p = s.properties();
        assertThat(p.getProperty("ssl.truststore.type")).isEqualTo("PEM");
        assertThat(p).doesNotContainKey("ssl.truststore.password");
        buildAndCloseConsumer(p);
    }

    @Test
    void sslWithoutTruststoreUsesJvmDefaultCas() {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of("SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL")));
        assertThat(s.properties()).doesNotContainKey("ssl.truststore.location");
        assertThat(s.describe()).contains("JVM default CAs");
        buildAndCloseConsumer(s.properties());
    }

    @Test
    void settingsGroupsAreNeverMixed() {
        Map<String, String> vars = new HashMap<>();
        vars.put("KAFKA_SECURITY_PROTOCOL", "SSL");
        vars.put("KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString());
        vars.put("KAFKA_SSL_TRUSTSTORE_PASSWORD", TRUST_PW);
        vars.put("SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL");
        vars.put("SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", caPem.toString());

        KafkaTlsSettings source = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(vars));
        KafkaTlsSettings internal = KafkaTlsSettings.resolve("INTERNAL_KAFKA_", env(vars));

        assertThat(source.prefixUsed()).isEqualTo("SOURCE_KAFKA_");
        assertThat(source.properties().getProperty("ssl.truststore.location")).isEqualTo(caPem.toString());
        assertThat(internal.prefixUsed()).isEqualTo("KAFKA_");
        assertThat(internal.properties().getProperty("ssl.truststore.location")).isEqualTo(truststoreJks.toString());
        assertThat(internal.properties().getProperty("ssl.truststore.password")).isEqualTo(TRUST_PW);
    }

    @Test
    void passwordCanComeFromAFileAndIsNeverInTheDescription() throws Exception {
        Path pwFile = dir.resolve("truststore-password");
        Files.writeString(pwFile, TRUST_PW + "\n");
        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString(),
                "SOURCE_KAFKA_SSL_TRUSTSTORE_PASSWORD_FILE", pwFile.toString())));
        assertThat(s.properties().getProperty("ssl.truststore.password")).isEqualTo(TRUST_PW);
        assertThat(s.describe()).doesNotContain(TRUST_PW).contains(truststoreJks.toString());
        assertThat(s.toString()).doesNotContain(TRUST_PW);
        buildAndCloseConsumer(s.properties());
    }

    @Test
    void missingTruststoreFailsAtStartupNamingTheVariableNotThePassword() {
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", dir.resolve("missing.jks").toString(),
                "SOURCE_KAFKA_SSL_TRUSTSTORE_PASSWORD", TRUST_PW))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION")
                .hasMessageNotContaining(TRUST_PW);
    }

    @Test
    void rejectsSaslAndUnknownStoreTypes() {
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("SOURCE_KAFKA_",
                env(Map.of("SOURCE_KAFKA_SECURITY_PROTOCOL", "SASL_SSL"))))
                .hasMessageContaining("not supported");
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString(),
                "SOURCE_KAFKA_SSL_TRUSTSTORE_TYPE", "BKS"))))
                .hasMessageContaining("JKS, PKCS12 or PEM");
    }

    @Test
    void clientKeystoreRequiresAPasswordAndWorksForMutualTls() {
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_KEYSTORE_LOCATION", clientP12.toString()))))
                .hasMessageContaining("SSL_KEYSTORE_PASSWORD");

        KafkaTlsSettings s = KafkaTlsSettings.resolve("SOURCE_KAFKA_", env(Map.of(
                "SOURCE_KAFKA_SECURITY_PROTOCOL", "SSL",
                "SOURCE_KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString(),
                "SOURCE_KAFKA_SSL_TRUSTSTORE_PASSWORD", TRUST_PW,
                "SOURCE_KAFKA_SSL_KEYSTORE_LOCATION", clientP12.toString(),
                "SOURCE_KAFKA_SSL_KEYSTORE_PASSWORD", KEY_PW)));
        assertThat(s.properties().getProperty("ssl.keystore.type")).isEqualTo("PKCS12");
        assertThat(s.describe()).doesNotContain(KEY_PW);
        buildAndCloseConsumer(s.properties());
    }

    @Test
    void tlsSettingsOverrideTheBaseProducerConfig() {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("INTERNAL_KAFKA_", env(Map.of("INTERNAL_KAFKA_SECURITY_PROTOCOL", "SSL")));
        Properties base = new Properties();
        base.setProperty("acks", "1");
        base.setProperty("security.protocol", "PLAINTEXT");
        Properties merged = s.applyTo(base);
        assertThat(merged.getProperty("acks")).isEqualTo("1");
        assertThat(merged.getProperty("security.protocol")).isEqualTo("SSL");
    }

    // ---- spec 001: PEM text from Vault (FR-030..FR-033) ----

    @Test
    @DisplayName("001/FR-030 PEM text configures a PEM truststore the real Kafka client accepts, with no file")
    void pemTextFromVaultIsAcceptedByTheRealKafkaClient() throws Exception {
        String pem = Files.readString(caPem);
        KafkaTlsSettings s = KafkaTlsSettings.resolve("KAFKA_", env(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", pem)));
        Properties p = s.properties();
        assertThat(p.getProperty("ssl.truststore.type")).isEqualTo("PEM");
        assertThat(p.getProperty("ssl.truststore.certificates")).startsWith("-----BEGIN CERTIFICATE-----");
        assertThat(p).doesNotContainKeys("ssl.truststore.location", "ssl.truststore.password");
        assertThat(s.describe()).contains("1 certificate(s)").doesNotContain("BEGIN CERTIFICATE");
        buildAndCloseConsumer(p);
    }

    @Test
    @DisplayName("001/FR-032 PEM copied from Vault with CRLF line endings and padding is accepted")
    void pemWithCrlfAndWhitespaceIsAccepted() throws Exception {
        String pem = "\n  " + Files.readString(caPem).replace("\n", "\r\n") + "  \r\n";
        KafkaTlsSettings s = KafkaTlsSettings.resolve("KAFKA_", env(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", pem)));
        assertThat(s.properties().getProperty("ssl.truststore.certificates")).doesNotContain("\r");
        buildAndCloseConsumer(s.properties());
    }

    @Test
    @DisplayName("001/FR-032 text that is not a PEM certificate fails naming the variable, never echoing the value")
    void nonPemTextFailsWithoutEchoingTheValue() {
        String secretLooking = "not-a-certificate-s3cr3t-value";
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("KAFKA_", env(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", secretLooking))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KAFKA_SSL_TRUSTSTORE_CERTIFICATES")
                .hasMessageNotContaining(secretLooking);
    }

    @Test
    @DisplayName("001/FR-032 a private key pasted by mistake is rejected")
    void privateKeyIsRejected() {
        String pem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n"
                + "-----BEGIN PRIVATE KEY-----\nMIIE\n-----END PRIVATE KEY-----";
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("KAFKA_", env(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", pem))))
                .hasMessageContaining("KAFKA_SSL_TRUSTSTORE_CERTIFICATES")
                .hasMessageNotContaining("MIIE");
    }

    @Test
    @DisplayName("001/FR-031 a truststore file and PEM text together fail naming both variables")
    void fileAndPemTogetherAreRejected() throws Exception {
        assertThatThrownBy(() -> KafkaTlsSettings.resolve("KAFKA_", env(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_LOCATION", truststoreJks.toString(),
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", Files.readString(caPem)))))
                .hasMessageContaining("KAFKA_SSL_TRUSTSTORE_LOCATION")
                .hasMessageContaining("KAFKA_SSL_TRUSTSTORE_CERTIFICATES");
    }

    @Test
    @DisplayName("001/FR-033 hostname verification stays on with PEM text")
    void hostnameVerificationStaysOnWithPem() throws Exception {
        KafkaTlsSettings s = KafkaTlsSettings.resolve("KAFKA_", env(Map.of(
                "KAFKA_SECURITY_PROTOCOL", "SSL",
                "KAFKA_SSL_TRUSTSTORE_CERTIFICATES", Files.readString(caPem))));
        assertThat(s.properties().getProperty("ssl.endpoint.identification.algorithm")).isEqualTo("https");
    }

    private static void buildAndCloseConsumer(Properties tls) {
        Properties p = new Properties();
        p.putAll(tls);
        p.setProperty(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1");
        p.setProperty(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        p.setProperty(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        new KafkaConsumer<byte[], byte[]>(p).close();
    }

    private static java.util.function.Function<String, String> env(Map<String, String> vars) {
        return vars::get;
    }

    private static void keytool(String... args) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(keytool);
        cmd.addAll(List.of(args));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(proc.getInputStream().readAllBytes());
        if (!proc.waitFor(60, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + out);
        }
    }
}

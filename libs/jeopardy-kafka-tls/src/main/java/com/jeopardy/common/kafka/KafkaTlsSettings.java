package com.jeopardy.common.kafka;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;

/**
 * Kafka client TLS settings for one cluster, read from environment variables and turned into Kafka client
 * properties. Shared by every Jeopardy app and tool (spec 001), so all of them connect to AWS MSK the same way.
 *
 * <p>Variables, for a cluster prefix such as {@code SOURCE_KAFKA_}:
 * <ul>
 *   <li>{@code <P>SECURITY_PROTOCOL}: {@code PLAINTEXT} (default) or {@code SSL}.</li>
 *   <li>{@code <P>SSL_TRUSTSTORE_LOCATION}: truststore file. JKS, PKCS12 or a PEM certificate file. When unset with
 *       SSL, the JVM's default CA bundle is used (it already trusts the Amazon roots that sign AWS MSK).</li>
 *   <li>{@code <P>SSL_TRUSTSTORE_CERTIFICATES}: the CA certificate(s) as PEM text, for platforms without secret
 *       file mounts such as Cloud Foundry (the value comes from Vault). Mutually exclusive with
 *       {@code SSL_TRUSTSTORE_LOCATION}.</li>
 *   <li>{@code <P>SSL_TRUSTSTORE_TYPE}: JKS, PKCS12 or PEM. Inferred from the file extension when unset.</li>
 *   <li>{@code <P>SSL_TRUSTSTORE_PASSWORD} or {@code <P>SSL_TRUSTSTORE_PASSWORD_FILE}: not used for PEM.</li>
 *   <li>Optional client certificate (mutual TLS): {@code <P>SSL_KEYSTORE_LOCATION}, {@code _TYPE},
 *       {@code _PASSWORD[_FILE]} and {@code <P>SSL_KEY_PASSWORD[_FILE]}.</li>
 * </ul>
 *
 * <p>Group fallback: a cluster uses its own prefix only when {@code <P>SECURITY_PROTOCOL} is set; otherwise all its
 * settings come from {@code KAFKA_*}. Settings are never mixed between two groups, so one cluster's truststore can
 * not be paired with another cluster's password.
 *
 * <p>Security rules: SASL is rejected (not supported yet, and silently connecting without it would be worse);
 * broker hostname verification is always on and cannot be switched off; files are checked at job start so a bad
 * mount fails the deploy, not the first fetch; passwords never appear in {@link #describe()} or exceptions.
 */
public final class KafkaTlsSettings {

    public static final String FALLBACK_PREFIX = "KAFKA_";

    private final String prefixUsed;
    private final String protocol;
    private final Properties properties;
    private final String description;

    private KafkaTlsSettings(String prefixUsed, String protocol, Properties properties, String description) {
        this.prefixUsed = prefixUsed;
        this.protocol = protocol;
        this.properties = properties;
        this.description = description;
    }

    public static KafkaTlsSettings fromEnvironment(String clusterPrefix) {
        return resolve(clusterPrefix, System::getenv);
    }

    public static KafkaTlsSettings resolve(String clusterPrefix, Function<String, String> env) {
        String prefix = notBlank(env.apply(clusterPrefix + "SECURITY_PROTOCOL")) != null ? clusterPrefix : FALLBACK_PREFIX;
        String protocol = upper(notBlank(env.apply(prefix + "SECURITY_PROTOCOL")));
        if (protocol == null) {
            protocol = "PLAINTEXT";
        }
        Properties props = new Properties();
        switch (protocol) {
            case "PLAINTEXT":
                return new KafkaTlsSettings(prefix, protocol, props, "PLAINTEXT (settings from " + prefix + "*)");
            case "SSL":
                break;
            default:
                throw new IllegalStateException(prefix + "SECURITY_PROTOCOL=" + protocol
                        + " is not supported. Use PLAINTEXT or SSL (SASL is not supported yet).");
        }
        props.setProperty("security.protocol", "SSL");
        // Hostname verification on, always. Kafka's default, set explicitly so a broker-side or inherited override
        // can never quietly turn it off.
        props.setProperty("ssl.endpoint.identification.algorithm", "https");

        StringBuilder desc = new StringBuilder("SSL (settings from ").append(prefix).append("*), truststore=");
        String trustLocation = notBlank(env.apply(prefix + "SSL_TRUSTSTORE_LOCATION"));
        String trustPem = notBlank(env.apply(prefix + "SSL_TRUSTSTORE_CERTIFICATES"));
        if (trustLocation != null && trustPem != null) {
            throw new IllegalStateException(prefix + "SSL_TRUSTSTORE_LOCATION and " + prefix
                    + "SSL_TRUSTSTORE_CERTIFICATES are both set. Use one: a truststore file or PEM text.");
        }
        if (trustPem != null) {
            String pem = normalisePem(prefix + "SSL_TRUSTSTORE_CERTIFICATES", trustPem);
            props.setProperty("ssl.truststore.type", "PEM");
            props.setProperty("ssl.truststore.certificates", pem);
            desc.append("PEM text from ").append(prefix).append("SSL_TRUSTSTORE_CERTIFICATES (")
                    .append(countCertificates(pem)).append(" certificate(s))");
        } else if (trustLocation == null) {
            desc.append("JVM default CAs");
        } else {
            String type = storeType(prefix + "SSL_TRUSTSTORE", trustLocation, env);
            requireReadableFile(prefix + "SSL_TRUSTSTORE_LOCATION", trustLocation);
            props.setProperty("ssl.truststore.location", trustLocation);
            props.setProperty("ssl.truststore.type", type);
            String pw = secret(prefix + "SSL_TRUSTSTORE_PASSWORD", env);
            if (pw != null && !"PEM".equals(type)) {
                props.setProperty("ssl.truststore.password", pw);
            }
            desc.append(trustLocation).append(" (").append(type).append(')');
        }

        String keyLocation = notBlank(env.apply(prefix + "SSL_KEYSTORE_LOCATION"));
        if (keyLocation == null) {
            desc.append(", client certificate=none");
        } else {
            String type = storeType(prefix + "SSL_KEYSTORE", keyLocation, env);
            requireReadableFile(prefix + "SSL_KEYSTORE_LOCATION", keyLocation);
            props.setProperty("ssl.keystore.location", keyLocation);
            props.setProperty("ssl.keystore.type", type);
            String storePw = secret(prefix + "SSL_KEYSTORE_PASSWORD", env);
            String keyPw = secret(prefix + "SSL_KEY_PASSWORD", env);
            if (!"PEM".equals(type) && storePw == null) {
                throw new IllegalStateException(prefix + "SSL_KEYSTORE_LOCATION is set but "
                        + prefix + "SSL_KEYSTORE_PASSWORD(_FILE) is not: a client private key must be protected.");
            }
            if (storePw != null) {
                props.setProperty("ssl.keystore.password", storePw);
            }
            if (keyPw != null) {
                props.setProperty("ssl.key.password", keyPw);
            }
            desc.append(", client certificate=").append(keyLocation).append(" (").append(type).append(')');
        }
        return new KafkaTlsSettings(prefix, protocol, props, desc.toString());
    }

    /** Copy of the Kafka client properties to merge into a source, sink or admin client config. */
    public Properties properties() {
        Properties copy = new Properties();
        copy.putAll(properties);
        return copy;
    }

    /** Merges these settings over {@code base} and returns it. TLS settings win over anything already present. */
    public Properties applyTo(Properties base) {
        for (Map.Entry<Object, Object> e : properties.entrySet()) {
            base.setProperty((String) e.getKey(), (String) e.getValue());
        }
        return base;
    }

    public boolean isTls() {
        return "SSL".equals(protocol);
    }

    public String prefixUsed() {
        return prefixUsed;
    }

    /** Log-safe summary: protocol, file paths and store types. Never passwords. */
    public String describe() {
        return description;
    }

    @Override
    public String toString() {
        return describe();
    }

    private static String storeType(String varPrefix, String location, Function<String, String> env) {
        String explicit = upper(notBlank(env.apply(varPrefix + "_TYPE")));
        String type = explicit != null ? explicit : inferType(location);
        if (!type.equals("JKS") && !type.equals("PKCS12") && !type.equals("PEM")) {
            throw new IllegalStateException(varPrefix + "_TYPE=" + type + " is not supported. Use JKS, PKCS12 or PEM.");
        }
        return type;
    }

    static String inferType(String location) {
        String lower = location.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".p12") || lower.endsWith(".pfx") || lower.endsWith(".pkcs12")) {
            return "PKCS12";
        }
        if (lower.endsWith(".pem") || lower.endsWith(".crt") || lower.endsWith(".cer")) {
            return "PEM";
        }
        return "JKS";
    }

    private static final String PEM_BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String PEM_END = "-----END CERTIFICATE-----";

    /**
     * Accepts PEM certificate text as copied from Vault: trims surrounding whitespace and turns CRLF into LF.
     * Rejects anything that is not one or more complete certificate blocks, naming the variable but never the value.
     */
    static String normalisePem(String var, String raw) {
        String pem = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (!pem.startsWith(PEM_BEGIN) || !pem.endsWith(PEM_END)
                || countCertificates(pem) == 0
                || pem.contains("PRIVATE KEY")) {
            throw new IllegalStateException(var + " does not contain PEM certificate text (expected one or more "
                    + PEM_BEGIN + " ... " + PEM_END + " blocks and nothing else).");
        }
        return pem + "\n";
    }

    private static int countCertificates(String pem) {
        int count = 0;
        int from = 0;
        while ((from = pem.indexOf(PEM_BEGIN, from)) >= 0) {
            count++;
            from += PEM_BEGIN.length();
        }
        return count;
    }

    private static void requireReadableFile(String var, String location) {
        Path p = Path.of(location);
        if (!Files.isRegularFile(p) || !Files.isReadable(p)) {
            throw new IllegalStateException(var + " points to " + location
                    + ", which is not a readable file. Check the secret mount.");
        }
    }

    /** Reads {@code VAR}, or the contents of the file named by {@code VAR_FILE} (Vault agent / CSI mounts). */
    private static String secret(String var, Function<String, String> env) {
        String direct = env.apply(var);
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }
        String file = notBlank(env.apply(var + "_FILE"));
        if (file == null) {
            return null;
        }
        try {
            String value = Files.readString(Path.of(file), StandardCharsets.UTF_8).strip();
            if (value.isEmpty()) {
                throw new IllegalStateException(var + "_FILE points to an empty file: " + file);
            }
            return value;
        } catch (IOException e) {
            // Path only, never content.
            throw new IllegalStateException(var + "_FILE could not be read: " + file, e);
        }
    }

    private static String notBlank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String upper(String v) {
        return v == null ? null : v.toUpperCase(Locale.ROOT);
    }
}

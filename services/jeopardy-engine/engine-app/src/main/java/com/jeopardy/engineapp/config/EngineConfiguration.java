package com.jeopardy.engineapp.config;

import com.jeopardy.common.kafka.KafkaTlsSettings;
import com.jeopardy.engineapp.EngineRuntime;
import com.jeopardy.engineapp.ops.EngineMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
public class EngineConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(EngineConfiguration.class);

    @Bean(destroyMethod = "")
    EngineRuntime engineRuntime(EngineProperties props, Environment env, MeterRegistry registry) {
        // KAFKA_SECURITY_PROTOCOL / KAFKA_SSL_* (spec 001): from the environment or Vault-backed properties.
        KafkaTlsSettings tls = KafkaTlsSettings.resolve(KafkaTlsSettings.FALLBACK_PREFIX, env::getProperty);
        LOG.info("Kafka TLS: {}", tls.describe());
        return new EngineRuntime(props, tls.properties(), new EngineMetrics(registry), Clock.systemUTC());
    }

    /** Starts the runtime after the web server is up and stops it first on shutdown. */
    @Bean
    SmartLifecycle engineLifecycle(EngineRuntime runtime) {
        return new SmartLifecycle() {
            @Override
            public void start() {
                runtime.start();
            }

            @Override
            public void stop() {
                runtime.close();
            }

            @Override
            public boolean isRunning() {
                return runtime.isRunning();
            }

            @Override
            public int getPhase() {
                return Integer.MAX_VALUE - 100;
            }
        };
    }
}

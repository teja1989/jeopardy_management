package com.jeopardy.processor.config;

import com.jeopardy.common.kafka.KafkaTlsSettings;
import com.jeopardy.processor.ProcessorRuntime;
import com.jeopardy.processor.lane.LaneWorker;
import com.jeopardy.processor.ops.ProcessorMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
public class ProcessorConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessorConfiguration.class);

    @Bean(destroyMethod = "")
    ProcessorRuntime processorRuntime(ProcessorProperties props, Environment env, MeterRegistry registry) {
        // KAFKA_SECURITY_PROTOCOL / KAFKA_SSL_* (spec 001): from the environment or Vault-backed properties.
        KafkaTlsSettings tls = KafkaTlsSettings.resolve(KafkaTlsSettings.FALLBACK_PREFIX, env::getProperty);
        LOG.info("Kafka TLS: {}", tls.describe());
        return new ProcessorRuntime(props, tls.properties(), new ProcessorMetrics(registry), Clock.systemUTC(),
                LaneWorker.CommitHook.NONE);
    }

    /** Starts the runtime after the web server is up and stops it first on shutdown (lanes commit, then close). */
    @Bean
    SmartLifecycle processorLifecycle(ProcessorRuntime runtime) {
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

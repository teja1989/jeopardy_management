package com.jeopardy.api.common.kafka;

import com.jeopardy.common.kafka.KafkaTlsSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Applies {@code KAFKA_SECURITY_PROTOCOL} / {@code KAFKA_SSL_*} (see {@link KafkaTlsSettings}) to every Kafka client
 * Spring Boot builds: consumers, producers and the admin client.
 *
 * <p>Done in code rather than {@code application.yml} placeholders so unset variables add nothing (an empty
 * {@code ssl.truststore.location} would make the client try to open "") and a bad mount fails startup with the
 * variable named. The settings go into {@code spring.kafka.properties}, which Boot applies last, so they win over
 * any typed {@code spring.kafka.ssl.*} value. Applied after binding, so a yml {@code spring.kafka.properties} entry
 * cannot override them either.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaTlsConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaTlsConfiguration.class);

    @Bean
    static BeanPostProcessor kafkaTlsPropertiesPostProcessor(Environment environment) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof KafkaProperties kafkaProperties) {
                    KafkaTlsSettings tls = KafkaTlsSettings.resolve(KafkaTlsSettings.FALLBACK_PREFIX, environment::getProperty);
                    tls.properties().forEach((k, v) -> kafkaProperties.getProperties().put((String) k, (String) v));
                    LOG.info("Kafka security: {}", tls.describe());
                }
                return bean;
            }
        };
    }
}

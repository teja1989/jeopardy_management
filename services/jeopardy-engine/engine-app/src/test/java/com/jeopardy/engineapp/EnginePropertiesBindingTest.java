package com.jeopardy.engineapp;

import com.jeopardy.engineapp.config.EngineProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** The shipped application.yml binds completely: no section silently left null (a startup NPE found on the local stack). */
class EnginePropertiesBindingTest {

    @Test
    @DisplayName("005/FR-062 application.yml binds every engine setting, including the ClickHouse writer")
    void applicationYmlBinds() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"))
                .forEach(ps -> env.getPropertySources().addLast(ps));
        EngineProperties p = Binder.get(env).bind("jeopardy.engine", EngineProperties.class).get();
        assertThat(p.analytics()).isNotNull();
        assertThat(p.analytics().writerEnabled()).isTrue();
        assertThat(p.analytics().interval()).isEqualTo(Duration.ofSeconds(2));
        assertThat(p.analytics().batchSize()).isEqualTo(1000);
        assertThat(p.mongo()).isNotNull();
        assertThat(p.kafka()).isNotNull();
    }
}

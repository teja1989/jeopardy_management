package com.jeopardy.processor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/** On Cloud Foundry the app logs in to Vault with the AppRole of its bound service (spec 007, FR-003). */
class VaultOnCloudFoundryTest {

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }

    static final String VCAP_SERVICES = "{\"user-provided\":[{\"name\":\"jeopardy-event-processor-vault\",\"label\":\"user-provided\","
            + "\"credentials\":{\"role-id\":\"role-from-service\",\"secret-id\":\"secret-from-service\"}}]}";

    private static ConfigurableApplicationContext start(String... extra) {
        String[] props = new String[extra.length + 2];
        props[0] = "VCAP_APPLICATION={\"application_name\":\"test\"}";
        props[1] = "VCAP_SERVICES=" + VCAP_SERVICES;
        System.arraycopy(extra, 0, props, 2, extra.length);
        return new SpringApplicationBuilder(Empty.class).web(WebApplicationType.NONE).properties(props).run();
    }

    @Test
    @DisplayName("007/FR-003 on CF the Vault AppRole comes from the bound jeopardy-event-processor-vault service; explicit env vars still win")
    void appRoleFromBoundService() {
        try (ConfigurableApplicationContext ctx = start()) {
            assertThat(ctx.getEnvironment().getProperty("spring.cloud.vault.app-role.role-id")).isEqualTo("role-from-service");
            assertThat(ctx.getEnvironment().getProperty("spring.cloud.vault.app-role.secret-id")).isEqualTo("secret-from-service");
        }
        try (ConfigurableApplicationContext ctx = start("VAULT_ROLE_ID=role-from-env")) {
            assertThat(ctx.getEnvironment().getProperty("spring.cloud.vault.app-role.role-id")).isEqualTo("role-from-env");
        }
    }
}

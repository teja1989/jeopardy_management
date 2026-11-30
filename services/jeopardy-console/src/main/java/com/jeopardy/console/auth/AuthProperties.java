package com.jeopardy.console.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Sign-in settings (spec 005, FR-001..FR-004). Secrets ({@code sessionSecret}, Azure AD client secret) come from
 * Vault ({@code secret/jeopardy/<env>/console}), never from this file.
 *
 * @param sessionSecret   HMAC key of the session cookie (at least 32 characters)
 * @param sessionTtl      session lifetime
 * @param cookieSecure    Secure flag on the cookie (true everywhere except local http)
 * @param publicUrl       the console's own origin, e.g. https://jeopardy.example.com: writes must come from it
 * @param readRole        Azure AD app role values mapped to READ, WRITE and ADMIN
 * @param local           the local username/password login (FR-004)
 */
@ConfigurationProperties("jeopardy.console.auth")
public record AuthProperties(
        String sessionSecret,
        Duration sessionTtl,
        boolean cookieSecure,
        String publicUrl,
        String readRole,
        String writeRole,
        String adminRole,
        String tenantId,
        String clientId,
        Local local) {

    public record Local(boolean enabled, String username, String password) {
    }

    public boolean azureConfigured() {
        return tenantId != null && !tenantId.isBlank() && clientId != null && !clientId.isBlank();
    }
}

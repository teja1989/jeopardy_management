package com.jeopardy.console.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionTokenTest {

    private static final String SECRET = "test-secret-that-is-long-enough-for-hmac-0123456789";
    private static final AuthProperties PROPS = new AuthProperties(SECRET, Duration.ofHours(12), true, null,
            "Jeopardy.Read", "Jeopardy.Write", "Jeopardy.Admin", "t", "c", null);

    @Test
    @DisplayName("005/FR-002 Azure AD app roles map to READ/WRITE/ADMIN; no role means READ; ADMIN implies WRITE and READ")
    void rolesFromAppRoles() {
        assertThat(SessionToken.roleOf(List.of("Jeopardy.Admin"), PROPS)).isEqualTo(Role.ADMIN);
        assertThat(SessionToken.roleOf(List.of("jeopardy.write", "Jeopardy.Read"), PROPS)).isEqualTo(Role.WRITE);
        assertThat(SessionToken.roleOf(List.of("Something.Else"), PROPS)).isEqualTo(Role.READ);
        assertThat(SessionToken.roleOf(null, PROPS)).isEqualTo(Role.READ);
        assertThat(Role.ADMIN.authorities()).containsExactlyInAnyOrder("ROLE_READ", "ROLE_WRITE", "ROLE_ADMIN");
        assertThat(Role.WRITE.authorities()).containsExactlyInAnyOrder("ROLE_READ", "ROLE_WRITE");
    }

    @Test
    @DisplayName("005/FR-001 the session cookie is signed and expires: tampered, foreign-key and expired tokens are refused")
    void sessionCookieIsSignedAndExpires() {
        Clock t0 = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);
        SessionToken tokens = new SessionToken(SECRET, Duration.ofHours(12), t0);
        String token = tokens.issue(tokens.principal("oid-1", "Ann", "ann@example.com", Role.WRITE, "azure-ad"));
        assertThat(tokens.verify(token)).get().extracting(SessionToken.Principal::role).isEqualTo(Role.WRITE);

        String[] parts = token.split("\\.");
        String forged = parts[0] + "." + parts[1].replace(parts[1].charAt(5), parts[1].charAt(5) == 'A' ? 'B' : 'A') + "." + parts[2];
        assertThat(tokens.verify(forged)).isEmpty();
        assertThat(new SessionToken(SECRET + "x", Duration.ofHours(12), t0).verify(token)).isEmpty();
        assertThat(tokens.verify("eyJhbGciOiJub25lIn0." + parts[1] + ".")).as("alg none").isEmpty();

        SessionToken later = new SessionToken(SECRET, Duration.ofHours(12), Clock.offset(t0, Duration.ofHours(13)));
        assertThat(later.verify(token)).isEmpty();
        assertThatThrownBy(() -> new SessionToken("short", Duration.ofHours(1), t0)).isInstanceOf(IllegalStateException.class);
    }
}

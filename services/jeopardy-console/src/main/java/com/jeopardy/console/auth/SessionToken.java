package com.jeopardy.console.auth;

import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The console's session cookie (spec 005, FR-001): a compact HS256 JWT holding who signed in and their role. Stateless,
 * so any console instance accepts it. Only HS256 is accepted, the signature is compared in constant time, and expired
 * tokens are refused.
 */
public final class SessionToken {

    public static final String COOKIE = "jeopardy_session";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC = Base64.getUrlDecoder();
    private static final String HEADER = ENC.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    /** Who is signed in. {@code subject}: Azure AD object id (or the local user name). */
    public record Principal(String subject, String name, String email, Role role, String provider, long expiresAtMs) {
    }

    private final byte[] key;
    private final Duration ttl;
    private final Clock clock;

    public SessionToken(String secret, Duration ttl, Clock clock) {
        if (secret == null || secret.length() < 32) {
            throw new IllegalStateException("jeopardy.console.auth.session-secret must be at least 32 characters (from Vault)");
        }
        this.key = secret.getBytes(StandardCharsets.UTF_8);
        this.ttl = ttl;
        this.clock = clock;
    }

    public Principal principal(String subject, String name, String email, Role role, String provider) {
        return new Principal(subject, name, email, role, provider, clock.millis() + ttl.toMillis());
    }

    public String issue(Principal p) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", p.subject());
        claims.put("name", p.name());
        claims.put("email", p.email());
        claims.put("role", p.role().name());
        claims.put("prv", p.provider());
        claims.put("iat", clock.millis() / 1000);
        claims.put("exp", p.expiresAtMs() / 1000);
        try {
            String body = HEADER + "." + ENC.encodeToString(JSON.writeValueAsBytes(claims));
            return body + "." + ENC.encodeToString(sign(body));
        } catch (Exception e) {
            throw new IllegalStateException("could not issue a session", e);
        }
    }

    public Optional<Principal> verify(String token) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !HEADER.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            byte[] expected = sign(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expected, DEC.decode(parts[2]))) {
                return Optional.empty();
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> c = JSON.readValue(DEC.decode(parts[1]), Map.class);
            long exp = ((Number) c.get("exp")).longValue() * 1000;
            if (exp <= clock.millis()) {
                return Optional.empty();
            }
            return Optional.of(new Principal((String) c.get("sub"), (String) c.get("name"), (String) c.get("email"),
                    Role.valueOf((String) c.get("role")), (String) c.get("prv"), exp));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private byte[] sign(String data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    /** Maps Azure AD app-role values to the console's role; unknown values are ignored, none means READ. */
    public static Role roleOf(List<String> appRoles, AuthProperties p) {
        List<Role> found = new java.util.ArrayList<>();
        if (appRoles != null) {
            for (String r : appRoles) {
                if (r == null) {
                    continue;
                }
                if (r.equalsIgnoreCase(p.adminRole())) {
                    found.add(Role.ADMIN);
                } else if (r.equalsIgnoreCase(p.writeRole())) {
                    found.add(Role.WRITE);
                } else if (r.equalsIgnoreCase(p.readRole())) {
                    found.add(Role.READ);
                }
            }
        }
        return Role.highest(found);
    }
}

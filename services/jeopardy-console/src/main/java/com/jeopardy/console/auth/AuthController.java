package com.jeopardy.console.auth;

import com.jeopardy.console.common.Features;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sign-in endpoints (FR-001, FR-004) and the admin's view of SSO and users (FR-005). */
@RestController
@RequestMapping("/api/v1")
public class AuthController {

    private final AuthProperties props;
    private final SessionToken tokens;
    private final UserStore users;
    private final LoginRateLimiter limiter;
    private final Environment env;
    private final Features features;

    public AuthController(AuthProperties props, SessionToken tokens, UserStore users, LoginRateLimiter limiter,
                          Environment env, Features features) {
        this.props = props;
        this.tokens = tokens;
        this.users = users;
        this.limiter = limiter;
        this.env = env;
        this.features = features;
    }

    public record LocalLogin(String username, String password) {
    }

    /** The local login is possible only with the {@code local} profile and the flag (FR-004). */
    boolean localLoginEnabled() {
        return props.local() != null && props.local().enabled() && env.acceptsProfiles(Profiles.of("local"));
    }

    @GetMapping("/auth/me")
    public Map<String, Object> me() {
        SessionToken.Principal p = CurrentUser.principal();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("authEnabled", true);
        res.put("provider", props.azureConfigured() ? "azure-ad" : "local");
        res.put("azureAdConfigured", props.azureConfigured());
        res.put("localLoginEnabled", localLoginEnabled());
        res.put("authenticated", p != null);
        res.put("user", p == null ? null : user(p));
        res.put("features", features.enabled());
        return res;
    }

    /** Starts Azure AD sign-in. */
    @GetMapping("/auth/login")
    public void login(HttpServletResponse response) throws IOException {
        if (!props.azureConfigured()) {
            response.sendError(HttpStatus.NOT_FOUND.value(), "Azure AD is not configured");
            return;
        }
        response.sendRedirect("/oauth2/authorization/" + SecurityConfiguration.REGISTRATION);
    }

    /** Local development only (FR-004): refused in every other profile. */
    @PostMapping("/auth/login")
    public ResponseEntity<Map<String, Object>> localLogin(@RequestBody(required = false) LocalLogin body,
                                                          HttpServletRequest request, HttpServletResponse response) {
        if (!localLoginEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "FORBIDDEN",
                    "message", "Local sign-in is disabled; use Microsoft sign-in."));
        }
        String username = body == null || body.username() == null ? "" : body.username().trim();
        LoginRateLimiter.RateLimitResult limit = limiter.checkAllowed(request.getRemoteAddr(), username);
        if (!limit.allowed()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(limit.retryAfterSeconds()))
                    .body(Map.of("error", "TOO_MANY_REQUESTS", "message", "Too many failed sign-ins; try again later."));
        }
        boolean ok = body != null && constantEquals(props.local().username(), username)
                && constantEquals(props.local().password(), body.password());
        if (!ok) {
            limiter.recordFailure(request.getRemoteAddr(), username);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "UNAUTHORIZED",
                    "message", "Invalid username or password."));
        }
        limiter.recordSuccess(request.getRemoteAddr(), username);
        SessionToken.Principal p = tokens.principal("local:" + username, username, null, Role.ADMIN, "local");
        users.signedIn(p, List.of());
        SecurityConfiguration.setCookie(response, tokens.issue(p), props, props.sessionTtl().toSeconds());
        return ResponseEntity.ok(Map.of("authenticated", true, "provider", "local", "user", user(p)));
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout(HttpServletResponse response) {
        SecurityConfiguration.setCookie(response, "", props, 0);
        return Map.of("authenticated", false);
    }

    /** SSO settings (never the secret) and everyone who signed in (FR-005). */
    @GetMapping("/admin/users")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> adminUsers(@RequestParam(defaultValue = "200") int limit) {
        Map<String, Object> sso = new LinkedHashMap<>();
        sso.put("provider", props.azureConfigured() ? "Azure AD (OIDC)" : "not configured (local development)");
        sso.put("tenantId", props.tenantId());
        sso.put("clientId", props.clientId());
        sso.put("redirectPath", "/login/oauth2/code/" + SecurityConfiguration.REGISTRATION);
        sso.put("roleMapping", Map.of("READ", props.readRole(), "WRITE", props.writeRole(), "ADMIN", props.adminRole()));
        sso.put("noRoleMeans", "READ");
        sso.put("sessionHours", props.sessionTtl().toHours());
        return Map.of("sso", sso, "users", users.list(limit));
    }

    private static Map<String, Object> user(SessionToken.Principal p) {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("username", p.subject());
        u.put("displayName", p.name());
        u.put("email", p.email() == null ? "" : p.email());
        u.put("roles", p.role().implied().stream().map(Enum::name).sorted().toList());
        u.put("role", p.role().name());
        u.put("provider", p.provider());
        u.put("expiresAt", Instant.ofEpochMilli(p.expiresAtMs()).toString());
        return u;
    }

    private static boolean constantEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }
}

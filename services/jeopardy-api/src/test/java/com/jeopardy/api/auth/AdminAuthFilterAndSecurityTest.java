package com.jeopardy.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.api.common.GlobalExceptionHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AdminAuthFilterAndSecurityTest {

    private AuthService authService;
    private AdminAuthFilter adminAuthFilter;
    private SecurityHeadersAndMdcFilter securityHeadersFilter;
    private String adminToken;

    @BeforeEach
    void setUp() {
        AuthProperties properties = new AuthProperties();
        properties.setEnabled(true);
        properties.setAdminUsername("admin");
        properties.setAdminPassword("s3cret!");
        properties.setJwtSecret("unit-test-hmac-secret-at-least-32-bytes-long");
        properties.setSessionTtlHours(4);

        ObjectMapper mapper = new ObjectMapper();
        authService = new AuthService(properties, mapper);
        adminAuthFilter = new AdminAuthFilter(
                authService, mapper, "http://localhost:3000,http://localhost:5173");
        securityHeadersFilter = new SecurityHeadersAndMdcFilter();

        AuthUser adminUser = authService.authenticateLocal("admin", "s3cret!").orElseThrow();
        adminToken = authService.issueToken(adminUser);
        MDC.clear();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void crossSiteOriginBlockedOnCookieAuthenticatedAdminPost() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/admin/blueprints");
        req.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        req.addHeader("Origin", "https://evil.attacker.example");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(req, res, (r, s) -> passed.set(true));

        assertThat(passed.get()).isFalse();
        assertThat(res.getStatus()).isEqualTo(403);
        assertThat(res.getContentAsString()).contains("CSRF_REJECTED");
    }

    @Test
    void crossSiteSecFetchSiteBlockedOnCookieAuthenticatedAdminPost() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/admin/blueprints");
        req.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        req.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(req, res, (r, s) -> passed.set(true));

        assertThat(passed.get()).isFalse();
        assertThat(res.getStatus()).isEqualTo(403);
        assertThat(res.getContentAsString()).contains("CSRF_REJECTED");
    }

    @Test
    void nullOriginAndCrossSiteRefererBlockedOnCookieAuthenticatedAdminMutations() throws Exception {
        MockHttpServletRequest nullOriginReq = new MockHttpServletRequest("DELETE", "/api/v1/admin/blueprints/bp-1");
        nullOriginReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        nullOriginReq.addHeader("Origin", "null");
        MockHttpServletResponse nullOriginRes = new MockHttpServletResponse();
        adminAuthFilter.doFilter(nullOriginReq, nullOriginRes, (r, s) -> {});
        assertThat(nullOriginRes.getStatus()).isEqualTo(403);

        MockHttpServletRequest badRefererReq = new MockHttpServletRequest("PATCH", "/api/v1/admin/blueprints/bp-1/status");
        badRefererReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        badRefererReq.addHeader("Referer", "https://phish.example/form");
        MockHttpServletResponse badRefererRes = new MockHttpServletResponse();
        adminAuthFilter.doFilter(badRefererReq, badRefererRes, (r, s) -> {});
        assertThat(badRefererRes.getStatus()).isEqualTo(403);
    }

    @Test
    void prefixSpoofedRefererAndUserinfoRefererBlockedWith403() throws Exception {
        // Prefix spoofing attack: must NEVER match allowedOrigin via startsWith()
        MockHttpServletRequest prefixSpoofReq = new MockHttpServletRequest("POST", "/api/v1/admin/configs/publish");
        prefixSpoofReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        prefixSpoofReq.addHeader("Referer", "http://localhost:3000.evil.com/pwn");
        MockHttpServletResponse prefixSpoofRes = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(prefixSpoofReq, prefixSpoofRes, (r, s) -> passed.set(true));

        assertThat(passed.get()).isFalse();
        assertThat(prefixSpoofRes.getStatus()).isEqualTo(403);
        assertThat(prefixSpoofRes.getContentAsString()).contains("CSRF_REJECTED");

        // Userinfo spoofing attack: http://localhost:3000@evil.com/pwn
        MockHttpServletRequest userinfoReq = new MockHttpServletRequest("POST", "/api/v1/admin/configs/publish");
        userinfoReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        userinfoReq.addHeader("Referer", "http://localhost:3000@evil.com/pwn");
        MockHttpServletResponse userinfoRes = new MockHttpServletResponse();
        AtomicBoolean userinfoPassed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(userinfoReq, userinfoRes, (r, s) -> userinfoPassed.set(true));

        assertThat(userinfoPassed.get()).isFalse();
        assertThat(userinfoRes.getStatus()).isEqualTo(403);
        assertThat(userinfoRes.getContentAsString()).contains("CSRF_REJECTED");

        // Prefix-spoofed Origin header must also be rejected
        MockHttpServletRequest spoofOriginReq = new MockHttpServletRequest("POST", "/api/v1/admin/configs/publish");
        spoofOriginReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        spoofOriginReq.addHeader("Origin", "http://localhost:3000.evil.com");
        MockHttpServletResponse spoofOriginRes = new MockHttpServletResponse();
        AtomicBoolean spoofOriginPassed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(spoofOriginReq, spoofOriginRes, (r, s) -> spoofOriginPassed.set(true));

        assertThat(spoofOriginPassed.get()).isFalse();
        assertThat(spoofOriginRes.getStatus()).isEqualTo(403);
    }

    @Test
    void sameOriginCookieAuthenticatedAdminPostAllowedAndSetsActorMdc() throws Exception {
        // 1. Allowed CORS origin
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/admin/blueprints");
        req.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        req.addHeader("Origin", "http://localhost:3000");
        req.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse res = new MockHttpServletResponse();

        AtomicBoolean passed = new AtomicBoolean(false);
        AtomicReference<String> seenActor = new AtomicReference<>();
        adminAuthFilter.doFilter(req, res, (r, s) -> {
            passed.set(true);
            seenActor.set(MDC.get(AdminAuthFilter.MDC_ACTOR));
        });

        assertThat(passed.get()).isTrue();
        assertThat(seenActor.get()).isEqualTo("admin");
        assertThat(MDC.get(AdminAuthFilter.MDC_ACTOR)).isNull();

        // 2. Request's own scheme+host+port origin (http://localhost:8080)
        MockHttpServletRequest selfOriginReq = new MockHttpServletRequest("POST", "/api/v1/admin/blueprints");
        selfOriginReq.setScheme("http");
        selfOriginReq.setServerName("localhost");
        selfOriginReq.setServerPort(8080);
        selfOriginReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        selfOriginReq.addHeader("Origin", "http://localhost:8080");
        MockHttpServletResponse selfOriginRes = new MockHttpServletResponse();
        AtomicBoolean selfPassed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(selfOriginReq, selfOriginRes, (r, s) -> selfPassed.set(true));
        assertThat(selfPassed.get()).isTrue();

        // 3. Fallback Referer matching allowed origin
        MockHttpServletRequest refererReq = new MockHttpServletRequest("PUT", "/api/v1/admin/blueprints");
        refererReq.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        refererReq.addHeader("Referer", "http://localhost:3000/workflows/bp-1");
        MockHttpServletResponse refererRes = new MockHttpServletResponse();
        AtomicBoolean refererPassed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(refererReq, refererRes, (r, s) -> refererPassed.set(true));
        assertThat(refererPassed.get()).isTrue();
    }

    @Test
    void opsPathsRequireSignedInOperatorOrAdminAndKeepCsrfChecks() throws Exception {
        String path = "/api/v1/ops/fallouts/FLT-1/assignment";
        String operatorToken = authService.issueToken(new AuthUser("agent.a", "Agent A", "a@example.test",
                java.util.List.of("Jeopardy.Operator"), "azure", Instant.now().plus(Duration.ofHours(1))));
        String viewerToken = authService.issueToken(new AuthUser("viewer", "Viewer", "v@example.test",
                java.util.List.of("Jeopardy.Viewer"), "azure", Instant.now().plus(Duration.ofHours(1))));

        // Anonymous: 401, never reaches the controller.
        MockHttpServletRequest anon = new MockHttpServletRequest("POST", path);
        MockHttpServletResponse anonRes = new MockHttpServletResponse();
        AtomicBoolean anonPassed = new AtomicBoolean(false);
        adminAuthFilter.doFilter(anon, anonRes, (r, s) -> anonPassed.set(true));
        assertThat(anonPassed.get()).isFalse();
        assertThat(anonRes.getStatus()).isEqualTo(401);

        // Signed in without operator/admin role: 403.
        MockHttpServletRequest viewer = new MockHttpServletRequest("POST", path);
        viewer.addHeader("Authorization", "Bearer " + viewerToken);
        MockHttpServletResponse viewerRes = new MockHttpServletResponse();
        AtomicBoolean viewerPassed = new AtomicBoolean(false);
        adminAuthFilter.doFilter(viewer, viewerRes, (r, s) -> viewerPassed.set(true));
        assertThat(viewerPassed.get()).isFalse();
        assertThat(viewerRes.getStatus()).isEqualTo(403);

        // Operator may move fallouts; the actor attribute is the token's user, not anything in the body.
        MockHttpServletRequest op = new MockHttpServletRequest("POST", path);
        op.addHeader("Authorization", "Bearer " + operatorToken);
        AtomicReference<Object> actor = new AtomicReference<>();
        adminAuthFilter.doFilter(op, new MockHttpServletResponse(),
                (r, s) -> actor.set(r.getAttribute(AuthService.AUTH_USER_REQUEST_ATTR)));
        assertThat(actor.get()).isInstanceOfSatisfying(AuthUser.class, u -> assertThat(u.username()).isEqualTo("agent.a"));

        // ...but an operator still cannot reach admin configuration.
        MockHttpServletRequest opAdmin = new MockHttpServletRequest("POST", "/api/v1/admin/fallout-routing/rules");
        opAdmin.addHeader("Authorization", "Bearer " + operatorToken);
        MockHttpServletResponse opAdminRes = new MockHttpServletResponse();
        AtomicBoolean opAdminPassed = new AtomicBoolean(false);
        adminAuthFilter.doFilter(opAdmin, opAdminRes, (r, s) -> opAdminPassed.set(true));
        assertThat(opAdminPassed.get()).isFalse();
        assertThat(opAdminRes.getStatus()).isEqualTo(403);

        // Cross-site cookie-authenticated move: CSRF rejected even for an admin.
        MockHttpServletRequest csrf = new MockHttpServletRequest("POST", path);
        csrf.setCookies(new Cookie(AuthService.SESSION_COOKIE_NAME, adminToken));
        csrf.addHeader("Origin", "https://evil.attacker.example");
        MockHttpServletResponse csrfRes = new MockHttpServletResponse();
        AtomicBoolean csrfPassed = new AtomicBoolean(false);
        adminAuthFilter.doFilter(csrf, csrfRes, (r, s) -> csrfPassed.set(true));
        assertThat(csrfPassed.get()).isFalse();
        assertThat(csrfRes.getStatus()).isEqualTo(403);
        assertThat(csrfRes.getContentAsString()).contains("CSRF_REJECTED");
    }

    @Test
    void bearerTokenAuthAllowedOnAdminPostRegardlessOfOrigin() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/admin/blueprints");
        req.addHeader("Authorization", "Bearer " + adminToken);
        req.addHeader("Origin", "https://external-automation.example");
        req.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);

        adminAuthFilter.doFilter(req, res, (r, s) -> passed.set(true));

        assertThat(passed.get()).isTrue();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(MDC.get(AdminAuthFilter.MDC_ACTOR)).isNull();
    }

    @Test
    void securityHeadersAndCorrelationIdMdcSetAndClearedProperly() throws Exception {
        // 1. Admin endpoint gets full OWASP headers + CSP + no-store + propagated valid correlationId
        MockHttpServletRequest adminReq = new MockHttpServletRequest("GET", "/api/v1/admin/blueprints");
        adminReq.addHeader("X-Correlation-Id", "corr-123.abc_9");
        MockHttpServletResponse adminRes = new MockHttpServletResponse();
        AtomicReference<String> mdcInsideChain = new AtomicReference<>();

        securityHeadersFilter.doFilter(adminReq, adminRes, (r, s) ->
                mdcInsideChain.set(MDC.get(SecurityHeadersAndMdcFilter.MDC_CORRELATION_ID)));

        assertThat(mdcInsideChain.get()).isEqualTo("corr-123.abc_9");
        assertThat(MDC.get(SecurityHeadersAndMdcFilter.MDC_CORRELATION_ID)).isNull();
        assertThat(adminRes.getHeader("X-Correlation-Id")).isEqualTo("corr-123.abc_9");
        assertThat(adminRes.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(adminRes.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(adminRes.getHeader("Referrer-Policy")).isEqualTo("strict-origin-when-cross-origin");
        assertThat(adminRes.getHeader("Permissions-Policy")).isEqualTo("geolocation=(), microphone=(), camera=()");
        assertThat(adminRes.getHeader("Content-Security-Policy"))
                .isEqualTo("default-src 'none'; frame-ancestors 'none'");
        assertThat(adminRes.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(adminRes.getHeader("Pragma")).isEqualTo("no-cache");

        // 2. Malicious correlation ID is replaced with UUID and MDC is cleared even on exception
        MockHttpServletRequest badCorrReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        badCorrReq.addHeader("X-Correlation-Id", "evil\r\nInjected: true");
        MockHttpServletResponse badCorrRes = new MockHttpServletResponse();
        FilterChain failingChain = (r, s) -> {
            throw new ServletException("boom");
        };

        assertThatThrownBy(() -> securityHeadersFilter.doFilter(badCorrReq, badCorrRes, failingChain))
                .isInstanceOf(ServletException.class);
        assertThat(MDC.get(SecurityHeadersAndMdcFilter.MDC_CORRELATION_ID)).isNull();
        assertThat(badCorrRes.getHeader("X-Correlation-Id"))
                .isNotBlank()
                .doesNotContain("evil")
                .matches("^[0-9a-fA-F-]{36}$");
        assertThat(badCorrRes.getHeader("Cache-Control")).isEqualTo("no-store");

        // 3. Non-/api path skips API CSP and admin no-store headers
        MockHttpServletRequest actuatorReq = new MockHttpServletRequest("GET", "/actuator/health");
        MockHttpServletResponse actuatorRes = new MockHttpServletResponse();
        securityHeadersFilter.doFilter(actuatorReq, actuatorRes, (r, s) -> {});
        assertThat(actuatorRes.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(actuatorRes.getHeader("Content-Security-Policy")).isNull();
        assertThat(actuatorRes.getHeader("Cache-Control")).isNull();
    }

    @Test
    void loginRateLimiterBlocksAfterMaxFailuresAndResetsOnSuccess() {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-28T10:00:00Z"));
        LoginRateLimiter limiter = new LoginRateLimiter(3, Duration.ofMinutes(5), 5, clock);
        AuthController controller = new AuthController(authService, limiter);

        MockHttpServletRequest loginReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        loginReq.setRemoteAddr("198.51.100.10");

        // 2 failures still permitted, then success resets counter
        for (int i = 0; i < 2; i++) {
            ResponseEntity<Map<String, Object>> badResp = controller.login(
                    new AuthController.LoginRequest("admin", "wrong"), loginReq, new MockHttpServletResponse());
            assertThat(badResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        MockHttpServletResponse okServletResp = new MockHttpServletResponse();
        ResponseEntity<Map<String, Object>> okResp = controller.login(
                new AuthController.LoginRequest("admin", "s3cret!"), loginReq, okServletResp);
        assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(okServletResp.getHeader(HttpHeaders.SET_COOKIE))
                .contains("HttpOnly")
                .contains("SameSite=Lax");
        assertThat(limiter.checkAllowed("198.51.100.10", "admin").remainingAttempts()).isEqualTo(3);

        // 3 consecutive failures with rotating spoofed X-Forwarded-For headers MUST still trip 429
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest spoofedReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            spoofedReq.setRemoteAddr("198.51.100.10");
            spoofedReq.addHeader("X-Forwarded-For", "10.0.0." + (i + 1));
            ResponseEntity<Map<String, Object>> badResp = controller.login(
                    new AuthController.LoginRequest("admin", "wrong"), spoofedReq, new MockHttpServletResponse());
            assertThat(badResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        MockHttpServletRequest fourthSpoofedReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        fourthSpoofedReq.setRemoteAddr("198.51.100.10");
        fourthSpoofedReq.addHeader("X-Forwarded-For", "10.99.99.99");
        ResponseEntity<Map<String, Object>> blockedResp = controller.login(
                new AuthController.LoginRequest("admin", "s3cret!"), fourthSpoofedReq, new MockHttpServletResponse());
        assertThat(blockedResp.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        String retryAfter = blockedResp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
        assertThat(retryAfter).isNotBlank();
        assertThat(Long.parseLong(retryAfter)).isGreaterThan(0L);

        // Advancing past the 5-minute window unblocks login
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertThat(limiter.checkAllowed("198.51.100.10", "admin").allowed()).isTrue();

        // Bounded eviction keeps map size capped under distinct IPs
        for (int i = 0; i < 20; i++) {
            limiter.recordFailure("203.0.113." + i, "user" + i);
        }
        assertThat(limiter.trackedKeyCount()).isLessThanOrEqualTo(5);
    }

    @Test
    void globalExceptionHandlerSanitizesErrorsAndIncludesCorrelationId() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        MDC.put(SecurityHeadersAndMdcFilter.MDC_CORRELATION_ID, "corr-err-42");

        // 1. ConstraintViolationException -> 400
        @SuppressWarnings("unchecked")
        ConstraintViolation<Object> violation = mock(ConstraintViolation.class);
        Path propertyPath = new Path() {
            @Override
            public java.util.Iterator<Node> iterator() {
                return java.util.Collections.emptyIterator();
            }

            @Override
            public String toString() {
                return "username";
            }
        };
        when(violation.getPropertyPath()).thenReturn(propertyPath);
        when(violation.getMessage()).thenReturn("must not be blank");
        ResponseEntity<Map<String, Object>> cvResp = handler.handleConstraintViolation(
                new ConstraintViolationException(Set.of(violation)));
        assertThat(cvResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> cvBody = cvResp.getBody();
        assertThat(cvBody).isNotNull();
        assertThat(cvBody).containsEntry("message", "username: must not be blank");
        assertThat(cvBody).containsEntry("correlationId", "corr-err-42");

        // 2. DataIntegrityViolationException -> 409 without SQL/table leakage
        ResponseEntity<Map<String, Object>> diResp = handler.handleDataIntegrityViolation(
                new DataIntegrityViolationException(
                        "ERROR: duplicate key value violates unique constraint \"pk_config_journey_blueprints\""));
        assertThat(diResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        Map<String, Object> diBody = diResp.getBody();
        assertThat(diBody).isNotNull();
        assertThat(String.valueOf(diBody.get("message")))
                .doesNotContain("pk_config_journey_blueprints")
                .doesNotContain("duplicate key");
        assertThat(diBody).containsEntry("correlationId", "corr-err-42");

        // 3. Generic Exception -> 500 with generic message and correlationId
        ResponseEntity<Map<String, Object>> genResp = handler.handleGeneric(
                new RuntimeException("NullPointerException at com.jeopardy.internal.SecretDao:99"));
        assertThat(genResp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        Map<String, Object> genBody = genResp.getBody();
        assertThat(genBody).isNotNull();
        assertThat(genBody).containsEntry("message", "Internal server error");
        assertThat(genBody).containsEntry("correlationId", "corr-err-42");
        assertThat(String.valueOf(genBody.get("message"))).doesNotContain("SecretDao");
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

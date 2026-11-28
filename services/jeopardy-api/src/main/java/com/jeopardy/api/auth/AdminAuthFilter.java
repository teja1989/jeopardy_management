package com.jeopardy.api.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces Admin authentication and CSRF defense-in-depth on all Workflow Studio configuration
 * endpoints ({@code /api/v1/admin/**}), and signed-in admin-or-operator access with the same CSRF checks on
 * operational writes ({@code /api/v1/ops/**}, e.g. moving a fallout to another team). Read-only Order Tracker, Overview Analytics, Consumer
 * Status API, and SSE streams remain accessible without admin credentials.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AdminAuthFilter extends OncePerRequestFilter {

    public static final String MDC_ACTOR = "actor";
    private static final String DEFAULT_ALLOWED_ORIGINS = "http://localhost:3000,http://localhost:5173";
    private static final Set<String> STATE_CHANGING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final AuthService authService;
    private final ObjectMapper objectMapper;
    private final Set<String> allowedOrigins;

    public AdminAuthFilter(AuthService authService, ObjectMapper objectMapper) {
        this(authService, objectMapper, DEFAULT_ALLOWED_ORIGINS);
    }

    @Autowired
    public AdminAuthFilter(
            AuthService authService,
            ObjectMapper objectMapper,
            @Value("${jeopardy.cors.allowed-origins:" + DEFAULT_ALLOWED_ORIGINS + "}")
            String allowedOriginsCsv) {
        this.authService = authService;
        this.objectMapper = objectMapper;
        this.allowedOrigins = parseAllowedOrigins(allowedOriginsCsv);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {

        String path = request.getRequestURI();
        boolean adminPath = path != null && (path.startsWith("/api/v1/admin/") || "/api/v1/admin".equals(path));
        // Operational writes (e.g. moving a fallout to another team): any signed-in admin or operator.
        boolean opsPath = path != null && (path.startsWith("/api/v1/ops/") || "/api/v1/ops".equals(path));
        if (!adminPath && !opsPath) {
            filterChain.doFilter(request, response);
            return;
        }

        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        if (!authService.getProperties().isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        Optional<AuthService.ResolvedAuth> resolvedOpt = authService.resolveAuthFromRequest(request);
        if (resolvedOpt.isEmpty()) {
            writeError(
                    response,
                    HttpServletResponse.SC_UNAUTHORIZED,
                    "UNAUTHORIZED",
                    adminPath
                            ? "Admin sign-in is required to view or edit Workflow Studio configurations."
                            : "Sign-in is required to change fallout ownership.");
            return;
        }

        AuthService.ResolvedAuth resolved = resolvedOpt.get();
        AuthUser user = resolved.user();
        if (opsPath && !adminPath) {
            if (!user.isAdmin() && !user.isOperator(authService.getProperties().getAzureAd().getOperatorRole())) {
                writeError(
                        response,
                        HttpServletResponse.SC_FORBIDDEN,
                        "FORBIDDEN",
                        "Your account needs the operator or admin role to change fallout ownership.");
                return;
            }
        } else if (!user.isAdmin()) {
            writeError(
                    response,
                    HttpServletResponse.SC_FORBIDDEN,
                    "FORBIDDEN",
                    "Your account does not have the ADMIN role required for Workflow Studio.");
            return;
        }

        if (resolved.source() == AuthService.AuthSource.COOKIE
                && isStateChangingMethod(request.getMethod())
                && !isCsrfAllowed(request)) {
            writeError(
                    response,
                    HttpServletResponse.SC_FORBIDDEN,
                    "CSRF_REJECTED",
                    "Cross-site cookie-authenticated admin mutation rejected.");
            return;
        }

        request.setAttribute(AuthService.AUTH_USER_REQUEST_ATTR, user);
        MDC.put(MDC_ACTOR, user.username() != null ? user.username() : "unknown");
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_ACTOR);
        }
    }

    private boolean isStateChangingMethod(String method) {
        return method != null && STATE_CHANGING_METHODS.contains(method.toUpperCase(Locale.ROOT));
    }

    private boolean isCsrfAllowed(HttpServletRequest request) {
        String secFetchSite = trimToNull(request.getHeader("Sec-Fetch-Site"));
        if (secFetchSite != null && "cross-site".equalsIgnoreCase(secFetchSite)) {
            return false;
        }

        String origin = trimToNull(request.getHeader("Origin"));
        if (origin != null) {
            return extractNormalizedOrigin(origin)
                    .map(normalized -> isOriginAllowed(normalized, request))
                    .orElse(false);
        }

        String referer = trimToNull(request.getHeader("Referer"));
        if (referer != null) {
            return extractNormalizedOrigin(referer)
                    .map(normalized -> isOriginAllowed(normalized, request))
                    .orElse(false);
        }

        // Neither Origin nor Referer present (e.g. non-browser CLI/smoke client):
        // allow only when Sec-Fetch-Site is absent or explicitly same-origin/none.
        return secFetchSite == null
                || "same-origin".equalsIgnoreCase(secFetchSite)
                || "none".equalsIgnoreCase(secFetchSite);
    }

    private boolean isOriginAllowed(String normalizedOrigin, HttpServletRequest request) {
        if (allowedOrigins.contains(normalizedOrigin)) {
            return true;
        }
        return buildRequestOrigin(request)
                .map(reqOrigin -> reqOrigin.equals(normalizedOrigin))
                .orElse(false);
    }

    private static Set<String> parseAllowedOrigins(String csv) {
        String source = (csv == null || csv.isBlank()) ? DEFAULT_ALLOWED_ORIGINS : csv;
        Set<String> parsed = Arrays.stream(source.split(","))
                .map(AdminAuthFilter::extractNormalizedOrigin)
                .flatMap(Optional::stream)
                .collect(Collectors.toUnmodifiableSet());
        if (parsed.isEmpty()) {
            return Set.of("http://localhost:3000", "http://localhost:5173");
        }
        return parsed;
    }

    /**
     * Parses a raw {@code Origin} or {@code Referer} URI via {@link URI#create(String)} and extracts
     * an exact {@code scheme://host[:port]} origin (rejecting prefix spoofing like
     * {@code http://localhost:3000.evil.com/pwn} and userinfo tricks).
     */
    static Optional<String> extractNormalizedOrigin(String rawUri) {
        String trimmed = trimToNull(rawUri);
        if (trimmed == null || "null".equalsIgnoreCase(trimmed)) {
            return Optional.empty();
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) {
                return Optional.empty();
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
                return Optional.empty();
            }
            return Optional.of(formatOrigin(lowerScheme, host.toLowerCase(Locale.ROOT), uri.getPort()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static Optional<String> buildRequestOrigin(HttpServletRequest request) {
        String scheme = trimToNull(request.getScheme());
        String host = trimToNull(request.getServerName());
        if (scheme == null || host == null) {
            return Optional.empty();
        }
        return Optional.of(formatOrigin(
                scheme.toLowerCase(Locale.ROOT),
                host.toLowerCase(Locale.ROOT),
                request.getServerPort()));
    }

    private static String formatOrigin(String scheme, String host, int port) {
        boolean defaultPort = port <= 0
                || ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);
        return defaultPort ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void writeError(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        body.put("authProvider", authService.getProperties().getProvider());
        String correlationId = MDC.get(SecurityHeadersAndMdcFilter.MDC_CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            body.put("correlationId", correlationId);
        }
        objectMapper.writeValue(response.getOutputStream(), body);
    }
}

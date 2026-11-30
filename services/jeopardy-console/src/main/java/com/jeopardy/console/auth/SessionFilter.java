package com.jeopardy.console.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Set;

/**
 * Authenticates each request from the session cookie (FR-001, FR-003) and refuses cross-site writes: a POST, PUT, PATCH
 * or DELETE to the API must carry an Origin (or Referer) of the console itself. With the SameSite=Lax cookie this
 * replaces CSRF tokens.
 */
public class SessionFilter extends OncePerRequestFilter {

    private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final SessionToken tokens;
    private final String publicOrigin;

    public SessionFilter(SessionToken tokens, String publicUrl) {
        this.tokens = tokens;
        this.publicOrigin = origin(publicUrl);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getRequestURI().startsWith("/api/") && !SAFE.contains(request.getMethod()) && !sameOrigin(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"FORBIDDEN\",\"message\":\"Cross-site request refused\"}");
            return;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (SessionToken.COOKIE.equals(c.getName())) {
                    tokens.verify(c.getValue()).ifPresent(p -> {
                        var auth = new UsernamePasswordAuthenticationToken(p, null,
                                p.role().authorities().stream().map(SimpleGrantedAuthority::new).toList());
                        SecurityContextHolder.getContext().setAuthentication(auth);
                    });
                }
            }
        }
        chain.doFilter(request, response);
    }

    boolean sameOrigin(HttpServletRequest request) {
        String own = publicOrigin != null ? publicOrigin
                : request.getScheme() + "://" + request.getServerName() + portSuffix(request.getScheme(), request.getServerPort());
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank() && !"null".equals(origin)) {
            return own.equalsIgnoreCase(origin(origin));
        }
        String referer = request.getHeader("Referer");
        return referer != null && own.equalsIgnoreCase(origin(referer));
    }

    static String origin(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI u = URI.create(url.trim());
            if (u.getScheme() == null || u.getHost() == null) {
                return null;
            }
            return u.getScheme().toLowerCase() + "://" + u.getHost().toLowerCase() + portSuffix(u.getScheme(), u.getPort());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String portSuffix(String scheme, int port) {
        if (port < 0 || ("https".equalsIgnoreCase(scheme) && port == 443) || ("http".equalsIgnoreCase(scheme) && port == 80)) {
            return "";
        }
        return ":" + port;
    }
}

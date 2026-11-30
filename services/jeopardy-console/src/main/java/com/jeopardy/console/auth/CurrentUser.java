package com.jeopardy.console.auth;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** The signed-in user, for attributing changes. Never taken from a request body. */
public final class CurrentUser {

    private CurrentUser() {
    }

    public static SessionToken.Principal principal() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.getPrincipal() instanceof SessionToken.Principal p ? p : null;
    }

    /** Whether the signed-in user holds a role (authorities are ROLE_READ, ROLE_WRITE, ROLE_ADMIN). */
    public static boolean hasRole(String role) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.getAuthorities().stream().anyMatch(g -> ("ROLE_" + role).equals(g.getAuthority()));
    }

    /** E-mail when known, else the name, else the subject; truncated to 128 characters. */
    public static String name() {
        SessionToken.Principal p = principal();
        if (p == null) {
            throw new IllegalStateException("no signed-in user");
        }
        String n = p.email() != null && !p.email().isBlank() ? p.email() : p.name() != null ? p.name() : p.subject();
        return n.length() > 128 ? n.substring(0, 128) : n;
    }
}

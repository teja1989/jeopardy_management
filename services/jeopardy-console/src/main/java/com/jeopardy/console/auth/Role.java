package com.jeopardy.console.auth;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** The console's three roles (spec 005, FR-002). ADMIN implies WRITE, which implies READ. */
public enum Role {
    READ, WRITE, ADMIN;

    /** The highest role among {@code roles}; READ when there is none (FR-002: signed in without a role = read-only). */
    public static Role highest(Collection<Role> roles) {
        return roles.contains(ADMIN) ? ADMIN : roles.contains(WRITE) ? WRITE : READ;
    }

    /** This role and every role it implies, for Spring Security authorities. */
    public Set<Role> implied() {
        return switch (this) {
            case ADMIN -> EnumSet.allOf(Role.class);
            case WRITE -> EnumSet.of(READ, WRITE);
            case READ -> EnumSet.of(READ);
        };
    }

    public List<String> authorities() {
        return implied().stream().map(r -> "ROLE_" + r.name()).toList();
    }
}

package com.jeopardy.api.fallouts.routing;

import com.jeopardy.api.auth.AuthService;
import com.jeopardy.api.auth.AuthUser;
import jakarta.servlet.http.HttpServletRequest;

/** The signed-in user recorded on routing changes; never taken from the request body. */
final class RoutingActor {

    private RoutingActor() {
    }

    static String of(HttpServletRequest request) {
        if (request != null && request.getAttribute(AuthService.AUTH_USER_REQUEST_ATTR) instanceof AuthUser user
                && user.username() != null && !user.username().isBlank()) {
            return user.username().length() > 128 ? user.username().substring(0, 128) : user.username();
        }
        // Only reachable when auth is disabled (local dev): the filter rejects unauthenticated calls otherwise.
        return "anonymous";
    }
}

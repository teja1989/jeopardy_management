package com.jeopardy.console.auth;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.info.InfoEndpoint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseCookie;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.util.List;
import java.util.Optional;

/**
 * Sign-in and access rules (spec 005, FR-001..FR-005, FR-040).
 *
 * <ul>
 *   <li>Actuator: health and info open; everything else needs the actuator user (HTTP basic, password from Vault).</li>
 *   <li>API: a valid session cookie; per-endpoint roles with {@code @PreAuthorize}. Unauthenticated API calls get 401
 *       (never a redirect), so the UI can show its sign-in screen.</li>
 *   <li>Azure AD (OIDC code flow) when tenant and client are configured; on success the console issues its own
 *       session cookie and records the user.</li>
 *   <li>The bundled UI (static files) is public; it holds no data.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
public class SecurityConfiguration {

    public static final String REGISTRATION = "azure";

    @Bean
    SessionToken sessionToken(AuthProperties props) {
        return new SessionToken(props.sessionSecret(), props.sessionTtl(), Clock.systemUTC());
    }

    @Bean
    @Order(1)
    SecurityFilterChain actuatorChain(HttpSecurity http, @Value("${jeopardy.console.actuator.username:ops}") String user,
                                      @Value("${jeopardy.console.actuator.password:}") String password) throws Exception {
        var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        var users = password == null || password.isBlank() ? new InMemoryUserDetailsManager()
                : new InMemoryUserDetailsManager(User.withUsername(user).password(encoder.encode(password)).roles("OPS").build());
        http.securityMatcher(EndpointRequest.toAnyEndpoint())
                .authorizeHttpRequests(a -> a.requestMatchers(EndpointRequest.to(HealthEndpoint.class, InfoEndpoint.class))
                        .permitAll().anyRequest().hasRole("OPS"))
                .userDetailsService(users)
                .httpBasic(Customizer.withDefaults())
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain appChain(HttpSecurity http, AuthProperties props, SessionToken tokens, UserStore users,
                                 Optional<ClientRegistrationRepository> registrations) throws Exception {
        http.csrf(c -> c.disable()) // same-origin check in SessionFilter + SameSite=Lax cookie
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)) // OIDC round trip only
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/v1/auth/**", "/login/**", "/oauth2/**").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(e -> e.defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                        new AntPathRequestMatcher("/api/**")))
                .addFilterBefore(new SessionFilter(tokens, props.publicUrl()), UsernamePasswordAuthenticationFilter.class)
                .logout(l -> l.disable());
        if (registrations.isPresent()) {
            http.oauth2Login(o -> o.clientRegistrationRepository(registrations.get())
                    .successHandler(successHandler(props, tokens, users))
                    .failureUrl("/?signin=failed"));
        }
        return http.build();
    }

    /** Azure AD as an OIDC provider, built from the tenant (no discovery call at start-up). */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
            "'${jeopardy.console.auth.tenant-id:}' != '' and '${jeopardy.console.auth.client-id:}' != ''")
    ClientRegistrationRepository azureRegistration(AuthProperties props,
                                                   @Value("${jeopardy.console.auth.client-secret:}") String secret,
                                                   @Value("${jeopardy.console.auth.authority:https://login.microsoftonline.com}")
                                                   String authority) {
        String base = authority.replaceAll("/+$", "") + "/" + props.tenantId();
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId(REGISTRATION)
                .clientId(props.clientId())
                .clientSecret(secret)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid", "profile", "email")
                .authorizationUri(base + "/oauth2/v2.0/authorize")
                .tokenUri(base + "/oauth2/v2.0/token")
                .jwkSetUri(base + "/discovery/v2.0/keys")
                .issuerUri(base + "/v2.0")
                .userNameAttributeName("oid")
                .clientName("Microsoft")
                .build());
    }

    static AuthenticationSuccessHandler successHandler(AuthProperties props, SessionToken tokens, UserStore users) {
        return (request, response, authentication) -> {
            OidcUser user = (OidcUser) authentication.getPrincipal();
            List<String> appRoles = user.getClaimAsStringList("roles");
            String email = firstNonBlank(user.getEmail(), user.getPreferredUsername());
            SessionToken.Principal p = tokens.principal(firstNonBlank(user.getClaimAsString("oid"), user.getSubject()),
                    firstNonBlank(user.getFullName(), email), email, SessionToken.roleOf(appRoles, props), "azure-ad");
            users.signedIn(p, appRoles);
            setCookie(response, tokens.issue(p), props, props.sessionTtl().toSeconds());
            if (request.getSession(false) != null) {
                request.getSession(false).invalidate(); // the HTTP session only carried the OIDC round trip
            }
            response.sendRedirect("/");
        };
    }

    public static void setCookie(HttpServletResponse response, String value, AuthProperties props, long maxAgeSeconds) {
        response.addHeader("Set-Cookie", ResponseCookie.from(SessionToken.COOKIE, value).httpOnly(true)
                .secure(props.cookieSecure()).sameSite("Lax").path("/").maxAge(maxAgeSeconds).build().toString());
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

}

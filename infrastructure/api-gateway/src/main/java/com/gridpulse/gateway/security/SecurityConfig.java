package com.gridpulse.gateway.security;

import com.gridpulse.gateway.Problems;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.web.server.WebFilter;

/**
 * Authentication and authorization at the gateway (ADR-0020).
 * Public: POST /api/v1/auth/login and CORS preflight. Everything else under /api/v1 needs a valid token (401 otherwise);
 * operational and fault-injection endpoints need the ADMIN role (403 otherwise). Any other path is denied.
 * Actuator is on the separate management port and is never routed.
 */
@Configuration
@EnableWebFluxSecurity
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    static SecretKey key(SecurityProperties p) {
        byte[] k = p.getJwtSecret().getBytes(StandardCharsets.UTF_8);
        if (k.length < 32) {
            throw new IllegalStateException("gridpulse.security.jwt-secret (env GRIDPULSE_JWT_SECRET) must be set and at least 32 bytes long");
        }
        return new SecretKeySpec(k, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecurityProperties p) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key(p)));
    }

    @Bean
    ReactiveJwtDecoder jwtDecoder(SecurityProperties p) {
        var decoder = NimbusReactiveJwtDecoder.withSecretKey(key(p)).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience() != null && jwt.getAudience().contains(p.getAudience())
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "audience mismatch", null));
        // zero clock skew: an expired token is rejected at its exp
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                JwtValidators.createDefaultWithIssuer(p.getIssuer()), audience));
        return decoder;
    }

    @Bean
    SecurityWebFilterChain chain(ServerHttpSecurity http, @org.springframework.beans.factory.annotation.Value("${management.server.port:8090}") int managementPort) {
        // Health/metrics are served on the separate management port (not routed, not in the Kubernetes Service): probes and Prometheus need no token there.
        // The same paths on the PUBLIC port stay behind authentication (and are not routed anyway).
        org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher mgmt = ex -> {
            var addr = ex.getRequest().getLocalAddress();
            boolean onMgmt = addr != null && addr.getPort() == managementPort && ex.getRequest().getPath().value().startsWith("/actuator/");
            return onMgmt ? org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult.match() : org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult.notMatch();
        };
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)          // bearer tokens in a header, no cookies
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .authorizeExchange(a -> a
                        .matchers(mgmt).permitAll()
                        .pathMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .pathMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .pathMatchers(HttpMethod.GET, "/api/v1/auth/verify-admin").hasRole("ADMIN")
                        .pathMatchers("/api/v1/dlq/**", "/api/v1/dlq", "/api/v1/replays/**", "/api/v1/reconciliation/**").hasRole("ADMIN")
                        .pathMatchers(HttpMethod.POST, "/api/v1/stations/*/offline", "/api/v1/stations/*/online",
                                "/api/v1/chargers/*/fault", "/api/v1/chargers/*/recover", "/api/v1/incidents/*/resolve").hasRole("ADMIN")
                        .pathMatchers(HttpMethod.PUT, "/api/v1/feeders/*/capacity").hasRole("ADMIN")
                        .pathMatchers("/api/v1/**").hasAnyRole("OPERATOR", "ADMIN")
                        .anyExchange().authenticated())   // not routed anywhere -> 404 after authentication, 401 before
                .oauth2ResourceServer(o -> o
                        .jwt(j -> j.jwtAuthenticationConverter(new ReactiveJwtAuthenticationConverterAdapter(this::convert)))
                        .authenticationEntryPoint((ex, e) -> unauthorized(ex))
                        .accessDeniedHandler((ex, e) -> forbidden(ex)))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((ex, ae) -> unauthorized(ex))
                        .accessDeniedHandler((ex, ade) -> forbidden(ex)))
                .build();
    }

    private static reactor.core.publisher.Mono<Void> unauthorized(org.springframework.web.server.ServerWebExchange ex) {
        ex.getResponse().getHeaders().set("WWW-Authenticate", "Bearer");
        return Problems.write(ex, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Authentication required",
                "A valid bearer token is required. Log in at POST /api/v1/auth/login.");
    }

    private static reactor.core.publisher.Mono<Void> forbidden(org.springframework.web.server.ServerWebExchange ex) {
        return Problems.write(ex, HttpStatus.FORBIDDEN, "FORBIDDEN", "Forbidden", "Your role does not allow this operation.");
    }

    private AbstractAuthenticationToken convert(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        Collection<GrantedAuthority> auth = (roles == null ? List.<String>of() : roles).stream()
                .<GrantedAuthority>map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList();
        return new JwtAuthenticationToken(jwt, auth, jwt.getClaimAsString(JwtClaimNames.SUB));
    }

    /** Client-asserted identity headers are removed before anything else; business services do not authenticate and must never see them. */
    @Bean
    WebFilter stripIdentityHeaders() {
        return new StripHeadersFilter();
    }
}

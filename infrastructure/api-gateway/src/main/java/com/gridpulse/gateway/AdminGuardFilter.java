package com.gridpulse.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Operator-only endpoints (DLQ inspection/replay, reconciliation runs, replays) are routed, but only with the header
 * X-Admin-Token equal to the configured token. With no token configured they are not reachable through the gateway at all (403).
 * Actuator and every other internal path are never routed (404).
 */
@Component
public class AdminGuardFilter implements GlobalFilter, Ordered {
    private static final Pattern ADMIN = Pattern.compile("^/api/v1/(dlq|replays|reconciliation)(/.*)?$");
    private final byte[] token;

    public AdminGuardFilter(@Value("${gridpulse.gateway.admin-token:}") String token) {
        this.token = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!ADMIN.matcher(exchange.getRequest().getPath().value()).matches()) {
            return chain.filter(exchange);
        }
        var given = exchange.getRequest().getHeaders().getFirst("X-Admin-Token");
        boolean ok = token.length > 0 && given != null && MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8));
        if (ok) {
            return chain.filter(exchange);
        }
        return Problems.write(exchange, HttpStatus.FORBIDDEN, "FORBIDDEN", "Operator endpoint",
                "This endpoint requires the operator token (X-Admin-Token) and is disabled when none is configured.");
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}

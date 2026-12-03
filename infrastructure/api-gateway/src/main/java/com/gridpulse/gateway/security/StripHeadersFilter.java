package com.gridpulse.gateway.security;

import com.gridpulse.gateway.CorrelationIdFilter;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Runs before Spring Security. (1) Removes client-supplied identity headers (X-User*, X-Auth*, X-Roles, legacy X-Admin-Token).
 * (2) Fixes the correlation id up front so that 401/403/login responses carry the same X-Correlation-Id as proxied ones.
 */
class StripHeadersFilter implements WebFilter, Ordered {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var incoming = exchange.getRequest().getHeaders().getFirst(CorrelationIdFilter.HEADER);
        var id = CorrelationIdFilter.isUuid(incoming) ? incoming : UUID.randomUUID().toString();
        var mutated = exchange.getRequest().mutate().headers(hs -> {
            new java.util.ArrayList<>(hs.headerNames()).stream().filter(StripHeadersFilter::forbidden).forEach(hs::remove);
            hs.set(CorrelationIdFilter.HEADER, id);
        }).build();
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(CorrelationIdFilter.HEADER, id);
            return Mono.empty();
        });
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    private static boolean forbidden(String name) {
        var n = name.toLowerCase();
        return n.startsWith("x-user") || n.startsWith("x-auth") || n.equals("x-roles") || n.equals("x-role") || n.equals("x-admin-token");
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }
}

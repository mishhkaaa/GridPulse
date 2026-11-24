package com.gridpulse.gateway;

import java.net.ConnectException;
import java.util.concurrent.TimeoutException;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

/** Turns every gateway-level failure into a controlled problem+json (never a stack trace or the default error body). */
@Component
@Order(-2)
public class GatewayErrors implements WebExceptionHandler {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GatewayErrors.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        HttpStatusCode status;
        String code;
        if (ex instanceof ResponseStatusException rse) {
            status = rse.getStatusCode();
            code = switch (status.value()) {
                case 404 -> "NOT_FOUND";
                case 503 -> "SERVICE_UNAVAILABLE";
                case 429 -> "RATE_LIMITED";
                default -> "GATEWAY_ERROR";
            };
        } else if (hasCause(ex, TimeoutException.class) || hasCause(ex, io.netty.handler.timeout.TimeoutException.class)) {
            status = HttpStatus.GATEWAY_TIMEOUT;
            code = "GATEWAY_TIMEOUT";
        } else if (unreachable(ex)) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            code = "SERVICE_UNAVAILABLE";
        } else {
            status = HttpStatus.BAD_GATEWAY;
            code = "GATEWAY_ERROR";
        }
        if (status.value() >= 500) {
            log.warn("gateway error {} {} -> {} ({})", exchange.getRequest().getMethod(), exchange.getRequest().getPath().value(), status.value(), ex.getClass().getName() + ": " + String.valueOf(ex.getMessage()).replaceAll("[\r\n]", " "));
        }
        return Problems.write(exchange, status, code, code.replace('_', ' ').toLowerCase(),
                "The request could not be completed by the gateway.");
    }

    /** The backend cannot be reached at all (refused, no route to a pod that was just deleted, unresolved, connection closed before a response): a controlled 503, retryable. */
    static boolean unreachable(Throwable ex) {
        return hasCause(ex, ConnectException.class) || hasCause(ex, java.net.NoRouteToHostException.class) || hasCause(ex, java.net.UnknownHostException.class)
                || hasCause(ex, java.nio.channels.ClosedChannelException.class) || hasCause(ex, reactor.netty.http.client.PrematureCloseException.class)
                || hasCause(ex, java.io.IOException.class);   // any other transport failure (reset, abort): the backend did not answer, which is unavailability, not a bad answer
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (var c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) return true;
        }
        return false;
    }
}

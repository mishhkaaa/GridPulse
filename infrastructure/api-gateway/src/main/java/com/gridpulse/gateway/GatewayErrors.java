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
        } else if (hasCause(ex, ConnectException.class)) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            code = "SERVICE_UNAVAILABLE";
        } else {
            status = HttpStatus.BAD_GATEWAY;
            code = "GATEWAY_ERROR";
        }
        return Problems.write(exchange, status, code, code.replace('_', ' ').toLowerCase(),
                "The request could not be completed by the gateway.");
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (var c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) return true;
        }
        return false;
    }
}

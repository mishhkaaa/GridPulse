package com.gridpulse.gateway;

import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** RFC 9457 problem+json writer with a stable machine-readable code (docs/contracts/error-handling.md). */
public final class Problems {
    private Problems() {}

    public static Mono<Void> write(ServerWebExchange ex, HttpStatusCode status, String code, String title, String detail) {
        var resp = ex.getResponse();
        if (resp.isCommitted()) {
            return Mono.error(new IllegalStateException(title));
        }
        resp.setStatusCode(status);
        resp.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        var corr = ex.getRequest().getHeaders().getFirst(CorrelationIdFilter.HEADER);
        var json = "{\"type\":\"urn:gridpulse:error:" + code.toLowerCase().replace('_', '-') + "\",\"title\":\"" + esc(title)
                + "\",\"status\":" + status.value() + ",\"code\":\"" + code + "\",\"detail\":\"" + esc(detail)
                + "\",\"instance\":\"" + esc(ex.getRequest().getPath().value()) + "\""
                + (corr != null ? ",\"correlationId\":\"" + esc(corr) + "\"" : "") + "}";
        var buf = resp.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8));
        return resp.writeWith(Mono.just(buf));
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("[\\r\\n]", " ");
    }
}

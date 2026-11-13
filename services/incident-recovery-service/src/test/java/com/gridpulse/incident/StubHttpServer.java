package com.gridpulse.incident;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Minimal programmable HTTP stub (JDK only) standing in for an owner service when testing the HTTP client layer. */
final class StubHttpServer implements AutoCloseable {
    record Request(String method, String path, String query, String body, Map<String, List<String>> headers) {}
    record Response(int status, String body, long delayMs) {
        static Response ok(String json) { return new Response(200, json, 0); }
        static Response status(int s) { return new Response(s, "", 0); }
        static Response slow(long ms) { return new Response(200, "{}", ms); }
    }

    private final HttpServer server;
    final List<Request> requests = new CopyOnWriteArrayList<>();
    final AtomicInteger count = new AtomicInteger();
    volatile Function<Request, Response> handler = r -> Response.status(404);

    StubHttpServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Request r = new Request(ex.getRequestMethod(), ex.getRequestURI().getPath(), ex.getRequestURI().getRawQuery(), body, ex.getRequestHeaders());
            requests.add(r);
            count.incrementAndGet();
            Response resp = handler.apply(r);
            if (resp.delayMs() > 0) {
                try { Thread.sleep(resp.delayMs()); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            byte[] out = resp.body().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            try {
                ex.sendResponseHeaders(resp.status(), out.length == 0 ? -1 : out.length);
                if (out.length > 0) ex.getResponseBody().write(out);
            } catch (IOException ignored) { /* client gave up (timeout test) */ }
            ex.close();
        });
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    @Override
    public void close() { server.stop(0); }
}

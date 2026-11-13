package com.gridpulse.platform.web;

import com.gridpulse.platform.messaging.EventCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

/** Accepts or creates X-Correlation-Id (UUID), exposes it in the MDC for logs/events, echoes it on the response. */
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Correlation-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String id = req.getHeader(HEADER);
        try {
            id = UUID.fromString(id).toString();
        } catch (RuntimeException e) {
            id = UUID.randomUUID().toString();
        }
        MDC.put(EventCodec.MDC_CORRELATION_ID, id);
        res.setHeader(HEADER, id);
        try {
            chain.doFilter(req, res);
        } finally {
            MDC.remove(EventCodec.MDC_CORRELATION_ID);
        }
    }
}

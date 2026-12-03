package com.gridpulse.gateway;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import java.time.Duration;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigBuilder;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

@Configuration
public class GatewayConfig {

    /** Rate limiting is per client address (first X-Forwarded-For hop if present, else the socket address). */
    @Bean
    public KeyResolver ipKeyResolver() {
        return exchange -> {
            var fwd = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
            if (fwd != null && !fwd.isBlank()) {
                return Mono.just(fwd.split(",")[0].trim());
            }
            var addr = exchange.getRequest().getRemoteAddress();
            return Mono.just(addr == null ? "unknown" : addr.getAddress().getHostAddress());
        };
    }

    /** Time limiter above the HTTP response timeout (20 s) so the HTTP timeout decides; the breaker opens on a failure rate. */
    @Bean
    public Customizer<ReactiveResilience4JCircuitBreakerFactory> defaultBreaker() {
        return f -> f.configureDefault(id -> new Resilience4JConfigBuilder(id)
                .timeLimiterConfig(TimeLimiterConfig.custom().timeoutDuration(Duration.ofSeconds(25)).build())
                .circuitBreakerConfig(CircuitBreakerConfig.custom()
                        .slidingWindowSize(20).minimumNumberOfCalls(10).failureRateThreshold(50)
                        .waitDurationInOpenState(Duration.ofSeconds(10)).permittedNumberOfCallsInHalfOpenState(3).build())
                .build());
    }
}

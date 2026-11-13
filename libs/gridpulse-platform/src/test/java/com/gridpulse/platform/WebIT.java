package com.gridpulse.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import com.gridpulse.platform.web.IdempotencyStore;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(classes = PlatformTestApp.class)
@AutoConfigureMockMvc
class WebIT extends PlatformIT {
    @Autowired MockMvc mvc;
    @Autowired IdempotencyStore idem;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcClient jdbc;

    @Test
    void validationErrorsListAllFieldsAndUseProblemJson() throws Exception {
        mvc.perform(post("/t/validate").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"\",\"count\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Content-Type", "application/problem+json"))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.type").value("urn:gridpulse:error:validation-failed"))
                .andExpect(jsonPath("$.errors.length()").value(2))
                .andExpect(jsonPath("$.correlationId").isNotEmpty())
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void malformedJsonIsMalformedRequest() throws Exception {
        mvc.perform(post("/t/validate").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void domainErrorsKeepTheirCodeAndStatus() throws Exception {
        mvc.perform(get("/t/conflict")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INSUFFICIENT_CAPACITY"));
        mvc.perform(get("/t/missing/" + UUID.randomUUID())).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/t/missing/not-a-uuid")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
        mvc.perform(get("/no/such/endpoint")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void unexpectedErrorsDoNotLeakInternals() throws Exception {
        String body = mvc.perform(get("/t/boom")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR")).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("secret internals").doesNotContain("IllegalStateException");
    }

    @Test
    void correlationIdIsGeneratedOrEchoed() throws Exception {
        mvc.perform(get("/t/conflict")).andExpect(header().exists("X-Correlation-Id"));
        UUID id = UUID.randomUUID();
        mvc.perform(get("/t/conflict").header("X-Correlation-Id", id.toString()))
                .andExpect(header().string("X-Correlation-Id", id.toString()))
                .andExpect(jsonPath("$.correlationId").value(id.toString()));
        mvc.perform(get("/t/conflict").header("X-Correlation-Id", "garbage")).andExpect(header().exists("X-Correlation-Id"));
    }

    @Test
    void idempotencyKeyReplaysSameBodyAndRejectsDifferentBody() {
        UUID key = UUID.randomUUID();
        var first = tx.execute(s -> {
            var r = idem.begin(key, "POST /x", IdempotencyStore.hash("body-A"));
            assertThat(r).isEmpty();
            idem.complete(key, 201, "{\"id\":1}");
            return r;
        });
        assertThat(first).isEmpty();
        var replay = tx.execute(s -> idem.begin(key, "POST /x", IdempotencyStore.hash("body-A")));
        assertThat(replay).isPresent();
        assertThat(replay.get().status()).isEqualTo(201);
        assertThat(replay.get().body()).contains("\"id\"");
        assertThatThrownBy(() -> tx.execute(s -> idem.begin(key, "POST /x", IdempotencyStore.hash("body-B"))))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).code()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void twentyConcurrentRequestsWithTheSameKeyProduceExactlyOneEffect() throws Exception {
        UUID key = UUID.randomUUID();
        AtomicInteger effects = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        java.util.List<Future<Integer>> results = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            results.add(pool.submit(() -> tx.execute(s -> {
                var r = idem.begin(key, "POST /y", IdempotencyStore.hash("same"));
                if (r.isPresent()) return r.get().status();
                effects.incrementAndGet();
                jdbc.sql("INSERT INTO test_business(id, value) VALUES (:i, 'idem')").param("i", UUID.randomUUID()).update();
                idem.complete(key, 201, "{}");
                return 201;
            })));
        }
        for (var f : results) assertThat(f.get()).isEqualTo(201);
        pool.shutdown();
        assertThat(effects.get()).isEqualTo(1);
    }
}

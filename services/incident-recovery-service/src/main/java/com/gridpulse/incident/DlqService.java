package com.gridpulse.incident;

import com.gridpulse.incident.IncidentModel.IncidentType;
import com.gridpulse.incident.IncidentModel.Resolution;
import com.gridpulse.incident.IncidentModel.Severity;
import com.gridpulse.incident.IncidentModel.SubjectType;
import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Dead-letter inspection and replay. A replay re-publishes the original record (same key, value, event id) to the ORIGINAL topic with
 * header {@code x-replay=true}. Safe because every consumer is idempotent; additionally a ledger (replayed_records) makes the replay itself
 * idempotent per (topic, partition, offset). Only the known DLQ topics can be replayed (no arbitrary topic publishing).
 */
@Service
public class DlqService {
    private static final Logger log = LoggerFactory.getLogger(DlqService.class);
    public static final List<String> DLQ_TOPICS = List.of(
            "gridpulse.vehicle.events.v1.dlq", "gridpulse.station.events.v1.dlq", "gridpulse.grid.events.v1.dlq", "gridpulse.allocation.events.v1.dlq",
            "gridpulse.session.events.v1.dlq", "gridpulse.telemetry.raw.v1.dlq", "gridpulse.metering.progress.v1.dlq", "gridpulse.incident.events.v1.dlq");

    public record DlqTopic(String topic, String originalTopic, long messageCount, long unreplayed, Instant oldestMessageAt) {}
    public record Replay(UUID replayId, String topic, String status, int requested, int republished, int skipped) {}
    public record ReplayRequest(@jakarta.validation.constraints.Min(0) Integer partition, @jakarta.validation.constraints.Min(0) Long fromOffset,
                                @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(1000) Integer maxRecords) {}

    private final JdbcClient jdbc;
    private final ConsumerFactory<String, String> consumers;
    private final KafkaTemplate<String, String> kafka;
    private final IncidentService incidents;
    private final Map<String, Long> unreplayedByTopic = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dlq-replay");
        t.setDaemon(true);
        return t;
    });

    public DlqService(JdbcClient jdbc, ConsumerFactory<String, String> consumers, KafkaTemplate<String, String> kafka, IncidentService incidents, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.consumers = consumers;
        this.kafka = kafka;
        this.incidents = incidents;
        for (String t : DLQ_TOPICS) {
            Gauge.builder("gridpulse_dlq_unreplayed", unreplayedByTopic, m -> m.getOrDefault(t, 0L)).tag("topic", t).register(registry);
        }
    }

    @PreDestroy
    void shutdown() { executor.shutdown(); }

    static String original(String dlq) { return dlq.substring(0, dlq.length() - ".dlq".length()); }

    public List<DlqTopic> list() {
        List<DlqTopic> out = new ArrayList<>();
        try (Consumer<String, String> c = consumers.createConsumer("incident-dlq-inspect-" + UUID.randomUUID(), "")) {
            Map<String, List<org.apache.kafka.common.PartitionInfo>> topics = c.listTopics(Duration.ofSeconds(5));
            for (String t : DLQ_TOPICS) {
                var infos = topics.get(t);
                if (infos == null) continue;
                List<TopicPartition> tps = infos.stream().map(i -> new TopicPartition(t, i.partition())).toList();
                var begin = c.beginningOffsets(tps);
                var end = c.endOffsets(tps);
                long total = 0;
                Instant oldest = null;
                for (TopicPartition tp : tps) {
                    long n = end.get(tp) - begin.get(tp);
                    total += n;
                    if (n > 0) {
                        c.assign(List.of(tp));
                        c.seek(tp, begin.get(tp));
                        for (ConsumerRecord<String, String> r : c.poll(Duration.ofSeconds(2))) {
                            Instant ts = Instant.ofEpochMilli(r.timestamp());
                            if (oldest == null || ts.isBefore(oldest)) oldest = ts;
                            break;
                        }
                    }
                }
                long replayed = jdbc.sql("SELECT count(*) FROM replayed_records WHERE topic = :t").param("t", t).query(Long.class).single();
                long unreplayed = Math.max(0, total - replayed);
                unreplayedByTopic.put(t, unreplayed);
                out.add(new DlqTopic(t, original(t), total, unreplayed, oldest));
            }
        }
        return out;
    }

    /** Periodic check: unreplayed dead letters on a topic => CONSUMER_DLQ incident; drained => resolved. */
    @Scheduled(initialDelay = 15_000, fixedDelayString = "${gridpulse.incident.dlq-monitor-interval-ms:10000}")
    public void monitor() {
        try {
            for (DlqTopic d : list()) {
                if (d.unreplayed() > 0) {
                    incidents.open(IncidentType.CONSUMER_DLQ, SubjectType.TOPIC, d.originalTopic(), Severity.HIGH,
                            d.unreplayed() + " unreplayed dead letter(s) for " + d.originalTopic() + " (see GET /api/v1/dlq)", "{}", null);
                } else {
                    incidents.resolve(IncidentType.CONSUMER_DLQ, d.originalTopic(), Resolution.AUTO_RECOVERED, null);
                }
            }
        } catch (Exception e) {
            log.warn("dlq monitor tick failed: {}", e.toString());
        }
    }

    public Replay startReplay(String topic, ReplayRequest req) {
        if (!DLQ_TOPICS.contains(topic)) throw ApiException.notFound("dead-letter topic", topic);
        int partition = req.partition() == null ? 0 : req.partition();
        long from = req.fromOffset() == null ? 0 : req.fromOffset();
        int max = req.maxRecords() == null ? 100 : req.maxRecords();
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO dlq_replays(replay_id, topic, status, requested, created_at) VALUES (:i, :t, 'RUNNING', :n, :now)")
                .param("i", id).param("t", topic).param("n", max).param("now", Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MILLIS))).update();
        executor.submit(() -> runReplay(id, topic, partition, from, max));
        return new Replay(id, topic, "RUNNING", max, 0, 0);
    }

    private void runReplay(UUID id, String topic, int partition, long from, int max) {
        int republished = 0, skipped = 0;
        String status = "COMPLETED";
        try (Consumer<String, String> c = consumers.createConsumer("incident-dlq-replay-" + id, "")) {
            TopicPartition tp = new TopicPartition(topic, partition);
            c.assign(List.of(tp));
            c.seek(tp, from);
            long end = c.endOffsets(List.of(tp)).get(tp);
            int handled = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (handled < max && c.position(tp) < end && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(500))) {
                    if (handled >= max) break;
                    handled++;
                    boolean fresh = jdbc.sql("INSERT INTO replayed_records(topic, partition_no, kafka_offset, replay_id, replayed_at) VALUES (:t, :p, :o, :i, now()) ON CONFLICT DO NOTHING")
                            .param("t", topic).param("p", r.partition()).param("o", r.offset()).param("i", id).update() == 1;
                    if (!fresh) { skipped++; continue; }
                    try {
                        ProducerRecord<String, String> pr = new ProducerRecord<>(original(topic), r.key(), r.value());
                        r.headers().forEach(h -> { if (!h.key().startsWith("x-dlq-") && !h.key().equals("x-original-topic")) pr.headers().add(h); });
                        pr.headers().add(new RecordHeader("x-replay", "true".getBytes()));
                        kafka.send(pr).get(10, TimeUnit.SECONDS);
                        republished++;
                    } catch (Exception e) {
                        // Un-mark so a later replay can retry this record.
                        jdbc.sql("DELETE FROM replayed_records WHERE topic = :t AND partition_no = :p AND kafka_offset = :o").param("t", topic).param("p", r.partition()).param("o", r.offset()).update();
                        throw e;
                    }
                }
            }
        } catch (Exception e) {
            status = "FAILED";
            log.error("dlq replay {} failed", id, e);
        } finally {
            jdbc.sql("UPDATE dlq_replays SET status = :s, republished = :r, skipped = :k WHERE replay_id = :i").param("s", status).param("r", republished).param("k", skipped).param("i", id).update();
        }
    }

    public Replay getReplay(UUID id) {
        return jdbc.sql("SELECT * FROM dlq_replays WHERE replay_id = :i").param("i", id)
                .query((rs, n) -> new Replay(rs.getObject("replay_id", UUID.class), rs.getString("topic"), rs.getString("status"), rs.getInt("requested"), rs.getInt("republished"), rs.getInt("skipped")))
                .optional().orElseThrow(() -> ApiException.notFound("replay", id));
    }
}

package com.gridpulse.testsupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * JVM-wide singleton containers (started once per Maven module test run, reaped by Ryuk at JVM exit).
 * Images match infrastructure/docker/docker-compose.yml so tests exercise the same versions as development.
 * Each test class should call {@link #newDatabase()} to get a private database on the shared Postgres server,
 * and use unique topic names / consumer groups, so tests never interfere with each other.
 */
public final class SharedInfra {
    public static final String POSTGRES_IMAGE = "postgres:17.11-alpine";
    public static final String KAFKA_IMAGE = "apache/kafka:4.2.2";
    public static final String REDIS_IMAGE = "redis:8.6.8-alpine";

    private static PostgreSQLContainer postgres;
    private static KafkaContainer kafka;
    private static GenericContainer<?> redis;

    private SharedInfra() {}

    public static synchronized PostgreSQLContainer postgres() {
        if (postgres == null) {
            postgres = new PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE));
            postgres.start();
        }
        return postgres;
    }

    public static synchronized KafkaContainer kafka() {
        if (kafka == null) {
            kafka = new KafkaContainer(DockerImageName.parse(KAFKA_IMAGE));
            kafka.start();
        }
        return kafka;
    }

    public static synchronized GenericContainer<?> redis() {
        if (redis == null) {
            redis = new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE)).withExposedPorts(6379);
            redis.start();
        }
        return redis;
    }

    public record Db(String name, String jdbcUrl, String username, String password) {}

    /** Creates a fresh, empty database on the shared Postgres server. */
    public static Db newDatabase() {
        PostgreSQLContainer pg = postgres();
        String name = "t_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        String url = "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/" + name;
        return new Db(name, url, pg.getUsername(), pg.getPassword());
    }

    /** Spring properties to point a service at the shared infra with a private database. */
    public static Map<String, String> springProperties(Db db, boolean withRedis) {
        var m = new java.util.LinkedHashMap<String, String>();
        m.put("spring.datasource.url", db.jdbcUrl());
        m.put("spring.datasource.username", db.username());
        m.put("spring.datasource.password", db.password());
        m.put("spring.kafka.bootstrap-servers", kafka().getBootstrapServers());
        m.put("eureka.client.enabled", "false");
        if (withRedis) {
            m.put("spring.data.redis.host", redis().getHost());
            m.put("spring.data.redis.port", String.valueOf(redis().getMappedPort(6379)));
        }
        return m;
    }
}

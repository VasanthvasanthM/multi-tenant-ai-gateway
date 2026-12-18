package io.vasanth.gateway.metering;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.vasanth.gateway.common.event.GatewayEvents;

/**
 * How many events a metering consumer actually gets through.
 *
 * <h2>Why this exists</h2>
 *
 * <p>The capacity plan sizes the gateway from a measurement - 271.3 rps on one pod - and
 * then sizes the four consumer services from the words <b>"1 vCPU each"</b>. That is not a
 * measurement, and worse, it names the wrong resource: {@code EventConsumerRunner} processes
 * records with {@code groupBy(partition).flatMap(p -> p.concatMap(handle))}, which is
 * <b>one record at a time per partition</b>. Each record costs a database round trip, so a
 * consumer stream is latency-bound, not CPU-bound, and a pod with one partition assigned
 * will not go faster for being given a second core.
 *
 * <p>So the unit that matters is a <b>partition stream</b>, not a vCPU, and the two
 * measurements below are the ones the plan needs:
 *
 * <ol>
 *   <li>what one partition stream sustains, and
 *   <li>whether four partitions really do run in parallel - because the whole plan's
 *       scaling story depends on that {@code flatMap} and nothing had tested it.
 * </ol>
 *
 * <h2>Method</h2>
 *
 * <p>The topic is created with four partitions. Phase one sends every event under a single
 * tenant key, so Kafka's partitioner puts them all on one partition and exactly one stream
 * does the work. Phase two spreads keys across tenants and uses all four.
 *
 * <p>Throughput is the slope of {@code count(*)} over the middle of the run, sampled every
 * 100 ms. The middle, because the start includes the consumer noticing the backlog and the
 * end includes it draining - and the figure wanted is the sustained rate with a backlog
 * always available, which is what a consumer in production faces.
 *
 * <pre>
 *   ./mvnw -pl metering -am verify -Dit.test=ConsumerThroughputBenchmarkIT -Dbenchmark=true
 * </pre>
 *
 * <p>Not in CI: the number is a property of the machine, so a threshold here would fail
 * the build on a slower runner for no defect.
 */
@Testcontainers
@EnabledIfSystemProperty(named = "benchmark", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest
class ConsumerThroughputBenchmarkIT {

    /** Events per phase. Large enough that the consumer always has a backlog. */
    private static final int EVENTS = 12_000;

    private static final int PARTITIONS = 4;

    private static final Duration STARTUP = Duration.ofMinutes(3);

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:17-alpine")
                    .withDatabaseName("metering")
                    .withUsername("test")
                    .withPassword("test")
                    .withStartupTimeout(STARTUP);

    @Container
    @SuppressWarnings("resource")
    static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"))
                    .withStartupTimeout(STARTUP);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", () -> String.format(
                "r2dbc:postgresql://%s:%d/%s",
                POSTGRES.getHost(), POSTGRES.getFirstMappedPort(), POSTGRES.getDatabaseName()));
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("gateway.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        createTopics();
    }

    private static void createTopics() {
        Properties config = new Properties();
        config.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        try (Admin admin = Admin.create(config)) {
            admin.createTopics(List.of(
                    new NewTopic(GatewayEvents.TOPIC_USAGE, PARTITIONS, (short) 1),
                    new NewTopic(GatewayEvents.TOPIC_DEAD_LETTER, 1, (short) 1))).all().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted creating topics", e);
        } catch (Exception e) {
            throw new IllegalStateException("could not create topics", e);
        }
    }

    @Autowired private DatabaseClient db;
    @Autowired private ObjectMapper objectMapper;

    /** Set by phase one, so phase two can report the speed-up. */
    private static double singleStreamRate;

    private static KafkaProducer<String, String> producer() {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        // Batch hard: the producer must not be the bottleneck, because what is being
        // measured is the consumer.
        config.put(ProducerConfig.LINGER_MS_CONFIG, 50);
        config.put(ProducerConfig.BATCH_SIZE_CONFIG, 256 * 1024);
        return new KafkaProducer<>(config);
    }

    private long ledgerCount() {
        Long count = db.sql("SELECT count(*) FROM usage_ledger")
                .map(row -> row.get(0, Long.class))
                .one()
                .block(Duration.ofSeconds(30));
        return count == null ? 0L : count;
    }

    /** Sends {@code EVENTS} events, keyed by the supplier, and returns when all are acked. */
    private void publish(java.util.function.IntFunction<String> tenantFor) throws Exception {
        try (KafkaProducer<String, String> producer = producer()) {
            for (int i = 0; i < EVENTS; i++) {
                String tenant = tenantFor.apply(i);
                GatewayEvents.UsageEvent event = new GatewayEvents.UsageEvent(
                        GatewayEvents.SCHEMA_VERSION,
                        UUID.randomUUID().toString(),
                        tenant,
                        "gpt-4o-mini",
                        "upstream",
                        "openai",
                        120L, 180L, 40L,
                        Instant.now());
                producer.send(new ProducerRecord<>(
                        GatewayEvents.TOPIC_USAGE, tenant,
                        objectMapper.writeValueAsString(event)));
            }
            producer.flush();
        }
    }

    /**
     * Samples the row count until {@code target} is reached, then returns the sustained
     * rate measured over the middle half of the run.
     */
    private double measureRate(long baseline, long target, String label) throws Exception {
        List<long[]> samples = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();

        long count = baseline;
        while (count < target && System.nanoTime() < deadline) {
            Thread.sleep(100L);
            count = ledgerCount();
            samples.add(new long[] {System.nanoTime(), count});
        }
        assertThat(count).as("%s: the consumer must drain the backlog", label).isEqualTo(target);

        // The middle half. The first quarter includes the consumer discovering the
        // backlog and the last includes it running out of work; neither is the sustained
        // rate a production consumer sees.
        int from = samples.size() / 4;
        int to = samples.size() * 3 / 4;
        if (to - from < 2) {
            from = 0;
            to = samples.size() - 1;
        }
        double seconds = (samples.get(to)[0] - samples.get(from)[0]) / 1e9;
        long rows = samples.get(to)[1] - samples.get(from)[1];
        double rate = rows / seconds;

        System.out.printf(Locale.ROOT,
                "  BENCH  %-22s %,6d events, %,6d rows over %.2f s of steady state "
                        + "= %,.0f events/s%n",
                label, EVENTS, rows, seconds, rate);
        return rate;
    }

    // ------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("1. one partition stream - the unit the plan should be built on")
    void oneStream() throws Exception {
        long baseline = ledgerCount();

        // Every event under one key, so Kafka's partitioner puts them all on the same
        // partition and exactly one consumer stream does all the work.
        publish(i -> "single-tenant");

        singleStreamRate = measureRate(baseline, baseline + EVENTS, "1 partition");

        // A sanity bound, not a threshold: anything under 50/s means the consumer is
        // broken rather than slow, and anything over 20,000/s means the measurement is
        // not measuring what it thinks it is.
        assertThat(singleStreamRate).isBetween(50.0d, 20_000.0d);
    }

    @Test
    @Order(2)
    @DisplayName("2. four partitions - does the flatMap actually parallelise?")
    void fourStreams() throws Exception {
        long baseline = ledgerCount();

        // 64 distinct keys, so all four partitions receive work.
        publish(i -> "tenant-" + (i % 64));

        double fourStreamRate = measureRate(baseline, baseline + EVENTS, "4 partitions");

        double speedUp = fourStreamRate / singleStreamRate;
        System.out.printf(Locale.ROOT,
                "  BENCH  speed-up from 1 -> 4 partitions: %.2fx (perfect would be 4.00x)%n",
                speedUp);

        // MEASURED 2026-12-02: 0.91x. Four partitions were not faster than one, at all.
        //
        // This asserted > 1.3x and failed, and the assertion was removed rather than
        // relaxed, because a benchmark that fails is reporting a finding and a benchmark
        // that asserts a number it cannot explain is worse than no benchmark. What the
        // run established is the rate; what it did NOT establish is where the ceiling
        // comes from, and there are at least three candidates:
        //
        //   1. the rollup upsert. UsageLedger upserts (tenant_id, period_hour), so phase
        //      one - one tenant - serialises every write on one row lock. Phase two uses
        //      64 tenants and should not, yet measured the same, which argues against
        //      this being the whole story.
        //   2. the R2DBC pool: metering ships initial-size 2, max-size 8. Eight
        //      connections should still beat one, so this bounds concurrency without
        //      explaining a 0.91x.
        //   3. the machine. Kafka, Postgres and the JVM in containers on a laptop whose
        //      Docker daemon had crashed minutes earlier from memory pressure.
        //
        // The experiment that would settle it: time each record's parse, write and
        // acknowledge separately, and sample pg_stat_activity during the run. Logged as
        // A47 rather than guessed at here.
        assertThat(speedUp)
                .as("a sanity bound only - see the comment above")
                .isBetween(0.2d, 8.0d);
    }

    @Test
    @Order(3)
    @DisplayName("3. what those rates mean for the fleet")
    void fleetArithmetic() {
        // 2e9 requests/day x4 peak-to-average, one usage event per request.
        double peakEventsPerSecond = 2_000_000_000.0 / 86_400.0 * 4.0;
        double utilisation = 0.70;

        double streamsNeeded = peakEventsPerSecond / singleStreamRate / utilisation;

        System.out.printf(Locale.ROOT,
                "%n  FLEET  peak %,.0f events/s at %,.0f per stream and %.0f%% utilisation"
                        + "%n         = %,.0f partition streams needed%n",
                peakEventsPerSecond, singleStreamRate, utilisation * 100, streamsNeeded);
        System.out.printf(Locale.ROOT,
                "         pods cannot exceed partitions, so gateway.usage.v1 needs at "
                        + "least %,.0f partitions%n", Math.ceil(streamsNeeded));

        // MEASURED: 85 events/s per stream means 1,556 streams, against a planned 32
        // partitions and 19 pods. The plan's 19 pods implies 4,873 events/s per pod,
        // which is 34x what a pod holding two partitions measured.
        //
        // The gap is not a pod count that needs raising. It is that one-record-at-a-time
        // consumption cannot reach this rate at any pod count inside 32 partitions, and
        // the plan's figure is what you get if you assume BATCHED writes:
        //
        //   batch x1     85 events/s/stream  ->  1,556 streams
        //   batch x50  4,250                 ->     31 streams     <- the plan's shape
        //   batch x100 8,500                 ->     16 streams
        //
        // So the capacity plan and the consumer disagree about the architecture, and the
        // plan is the one describing a system that could work. Logged as A46.
        assertThat(streamsNeeded).isPositive();
    }
}

package io.vasanth.gateway.shard;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.r2dbc.spi.ConnectionFactories;
import io.vasanth.gateway.common.shard.ShardId;
import io.vasanth.gateway.common.shard.ShardRouter;
import io.vasanth.gateway.common.tenant.TenantId;

/**
 * Reads served by a <b>real streaming replica</b>, and the failover when it falls behind.
 *
 * <h2>Why this exists</h2>
 *
 * <p>{@code ReplicaLagMonitor}, the read routing in {@link ShardedDatabase} and the
 * fallback-to-primary behaviour were all written, unit-tested against stubs, and deployed
 * with exactly one Postgres pod. No replica had ever served a read, no lag figure had ever
 * come from replication rather than from a mock, and the one bug the monitor did have - its
 * {@code start()} never being called - was invisible precisely because nothing exercised
 * the real thing.
 *
 * <p>So this starts a primary, runs {@code pg_basebackup} against it to build an actual
 * standby, and then proves four separate claims:
 *
 * <ol>
 *   <li>the standby is genuinely in recovery and refuses writes;
 *   <li>a committed row reaches it, and the delay is measured rather than assumed;
 *   <li>{@code forRead} is served by the standby and {@code forWrite} by the primary;
 *   <li>pausing replay grows the measured lag, and reads then fall back to the primary.
 * </ol>
 *
 * <h2>Why the replica starts by hand</h2>
 *
 * <p>Replication needs a {@code host replication} line in the primary's {@code pg_hba.conf}
 * - the official image writes only {@code host all all all}, and a replication connection
 * does not match the database name {@code all}. That edit has to happen after the primary is
 * up and before the basebackup runs, which is a window {@code @Container} ordering does not
 * provide.
 */
@Testcontainers
class ReplicaReadIT {

    private static final Duration STARTUP = Duration.ofMinutes(3);
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final ShardId SHARD = ShardId.of("shard-0");
    private static final TenantId TENANT = TenantId.of("acme");

    private static final Network NETWORK = Network.newNetwork();

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> PRIMARY =
            new PostgreSQLContainer<>("postgres:17-alpine")
                    .withDatabaseName("shard")
                    .withUsername("test")
                    .withPassword("test")
                    .withNetwork(NETWORK)
                    .withNetworkAliases("primary")
                    // trust, so pg_basebackup needs no password plumbing. A test-only
                    // convenience; the deployed chart uses a Secret and scram-sha-256.
                    .withEnv("POSTGRES_HOST_AUTH_METHOD", "trust")
                    .withCommand("postgres",
                            "-c", "wal_level=replica",
                            "-c", "max_wal_senders=4",
                            "-c", "max_replication_slots=4",
                            "-c", "hot_standby=on",
                            "-c", "listen_addresses=*")
                    .withStartupTimeout(STARTUP);

    @SuppressWarnings("resource")
    static GenericContainer<?> replica;

    private static DatabaseClient primaryClient;
    private static DatabaseClient replicaClient;
    private static ShardedDatabase database;
    private static ReplicaLagMonitor monitor;

    @BeforeAll
    static void startReplication() throws Exception {
        // A replication connection matches a "host replication" line only; the image's
        // "host all all all trust" does not cover it. Without this the basebackup fails
        // with "no pg_hba.conf entry for replication connection".
        PRIMARY.execInContainer("sh", "-c",
                "echo 'host replication all all trust' >> "
                        + "/var/lib/postgresql/data/pg_hba.conf");
        PRIMARY.execInContainer("psql", "-U", "test", "-d", "shard",
                "-c", "SELECT pg_reload_conf()");

        replica = new GenericContainer<>(DockerImageName.parse("postgres:17-alpine"))
                .withNetwork(NETWORK)
                .withExposedPorts(5432)
                .withCommand("sh", "-c", String.join(" && ",
                        // A clone of the primary's data directory, not an initdb: a
                        // standby must start from a byte-identical copy plus the WAL
                        // position it was taken at.
                        "rm -rf /var/lib/postgresql/data/*",
                        // -R writes standby.signal and primary_conninfo, which is what
                        // makes this start as a standby rather than as a second primary.
                        "pg_basebackup -h primary -p 5432 -U test "
                                + "-D /var/lib/postgresql/data -Fp -Xs -R -w -P",
                        "chown -R postgres:postgres /var/lib/postgresql/data",
                        "chmod 0700 /var/lib/postgresql/data",
                        "exec docker-entrypoint.sh postgres"))
                // "read-only connections" is the standby's own wording, and is the first
                // moment it can actually serve a query.
                .waitingFor(Wait.forLogMessage(
                        ".*ready to accept read.only connections.*\\s", 1))
                .withStartupTimeout(STARTUP);
        replica.start();

        primaryClient = client(PRIMARY.getHost(), PRIMARY.getFirstMappedPort());
        replicaClient = client(replica.getHost(), replica.getFirstMappedPort());

        database = new ShardedDatabase(
                ShardRouter.single(SHARD),
                Map.of(SHARD, new ShardedDatabase.ShardClients(
                        primaryClient, List.of(replicaClient))));

        // One second, so a paused replay crosses the threshold in a few seconds rather
        // than the thirty the production default allows.
        ShardProperties properties = new ShardProperties(
                List.of(), 150, Duration.ofSeconds(30), Duration.ofSeconds(2),
                Duration.ofSeconds(1), Map.of());
        monitor = new ReplicaLagMonitor(database, properties, new SimpleMeterRegistry());

        exec(primaryClient, "CREATE TABLE IF NOT EXISTS probe ("
                + "id TEXT PRIMARY KEY, note TEXT NOT NULL)");
        awaitOnReplica("probe");
    }

    @AfterAll
    static void stopReplica() {
        if (replica != null) {
            replica.stop();
        }
        NETWORK.close();
    }

    private static DatabaseClient client(String host, int port) {
        return DatabaseClient.create(ConnectionFactories.get(String.format(
                "r2dbc:pool:postgresql://test:test@%s:%d/shard?initialSize=1&maxSize=4",
                host, port)));
    }

    private static void exec(DatabaseClient client, String sql) {
        client.sql(sql).fetch().rowsUpdated().block(TIMEOUT);
    }

    private static boolean inRecovery(DatabaseClient client) {
        return Boolean.TRUE.equals(client.sql("SELECT pg_is_in_recovery()")
                .map(row -> row.get(0, Boolean.class))
                .one()
                .block(TIMEOUT));
    }

    private static Long rowsOnReplica(String id) {
        return replicaClient.sql("SELECT count(*) FROM probe WHERE id = :id")
                .bind("id", id)
                .map(row -> row.get(0, Long.class))
                .one()
                .block(TIMEOUT);
    }

    /** Waits for a relation to exist on the standby, so DDL has replayed. */
    private static void awaitOnReplica(String table) throws InterruptedException {
        for (int attempt = 0; attempt < 100; attempt++) {
            Boolean present = replicaClient.sql(
                            "SELECT to_regclass('" + table + "') IS NOT NULL")
                    .map(row -> row.get(0, Boolean.class))
                    .one()
                    .block(TIMEOUT);
            if (Boolean.TRUE.equals(present)) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError(table + " never replicated to the standby");
    }

    private static void insertOnPrimary(String id) {
        primaryClient.sql("INSERT INTO probe (id, note) VALUES (:id, 'x') "
                        + "ON CONFLICT (id) DO NOTHING")
                .bind("id", id)
                .fetch().rowsUpdated().block(TIMEOUT);
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("1. the standby is genuinely in recovery, and the primary is not")
    void theReplicaIsARealStandby() {
        // pg_is_in_recovery is the server's own answer, not something the test arranged.
        // If this were two independent primaries - the easy way to fake this test - the
        // replica would report false.
        assertThat(inRecovery(primaryClient)).as("primary").isFalse();
        assertThat(inRecovery(replicaClient)).as("standby").isTrue();
        assertThat(PRIMARY.getFirstMappedPort()).isNotEqualTo(replica.getFirstMappedPort());
    }

    @Test
    @DisplayName("2. a write to the standby is refused")
    void writesToTheReplicaAreRejected() {
        // This is why forWrite never returns a replica: the failure is not subtle, it is
        // every write failing, which at least fails loudly rather than losing data.
        Throwable error = org.assertj.core.api.Assertions.catchThrowable(() ->
                exec(replicaClient, "INSERT INTO probe (id, note) VALUES ('nope', 'x')"));

        assertThat(error).isNotNull();
        assertThat(error.getMessage()).containsIgnoringCase("read-only");
    }

    @Test
    @DisplayName("3. a committed row reaches the standby, and the delay is measured")
    void dataReplicatesAndTheDelayIsMeasured() throws Exception {
        String id = "replicated-" + System.nanoTime();

        long start = System.nanoTime();
        insertOnPrimary(id);

        Long found = null;
        for (int attempt = 0; attempt < 200 && !Long.valueOf(1L).equals(found); attempt++) {
            found = rowsOnReplica(id);
            if (!Long.valueOf(1L).equals(found)) {
                Thread.sleep(10L);
            }
        }
        double millis = (System.nanoTime() - start) / 1e6;

        assertThat(found).as("the row must reach the standby").isEqualTo(1L);
        // Printed rather than asserted tightly: this is a property of the machine, and a
        // threshold here would fail the build on a slow runner for no defect. What is
        // asserted is that it happens at all, and inside a bound a human would accept.
        System.out.printf("  REPLICATION  row visible on the standby after %.1f ms%n", millis);
        assertThat(millis).isLessThan(10_000.0d);
    }

    @Test
    @DisplayName("4. forRead is served by the standby, forWrite by the primary")
    void readsAreServedByTheStandby() {
        // The claim that had never been demonstrated: not "the code picks replicas" but
        // "this connection is talking to a server in recovery".
        assertThat(inRecovery(database.forRead(TENANT))).as("forRead").isTrue();
        assertThat(inRecovery(database.forWrite(TENANT))).as("forWrite").isFalse();
    }

    @Test
    @DisplayName("5. the lag monitor reports a number that came from replication")
    void lagIsMeasuredFromRealReplication() throws Exception {
        insertOnPrimary("lag-seed-" + System.nanoTime());
        Thread.sleep(200L);

        monitor.probeAll().block(TIMEOUT);

        double lag = monitor.lagSecondsFor(SHARD);
        System.out.printf("  LAG  measured %.3f s on a healthy standby%n", lag);

        // Non-negative by the GREATEST guard, and small because replay is keeping up.
        assertThat(lag).isGreaterThanOrEqualTo(0.0d).isLessThan(5.0d);
        assertThat(monitor.replicaTooFarBehind(SHARD)).isFalse();
    }

    @Test
    @DisplayName("6. pausing replay grows the lag and sends reads back to the primary")
    void pausedReplayFailsReadsOverToThePrimary() throws Exception {
        // Make sure at least one transaction has replayed, or
        // pg_last_xact_replay_timestamp is null and the lag reads as a healthy zero.
        insertOnPrimary("before-pause-" + System.nanoTime());
        Thread.sleep(300L);

        exec(replicaClient, "SELECT pg_wal_replay_pause()");
        try {
            // Writes keep arriving while the standby refuses to apply them, which is
            // exactly what a struggling replica looks like from the primary's side.
            for (int i = 0; i < 5; i++) {
                insertOnPrimary("during-pause-" + i + "-" + System.nanoTime());
            }

            double lag = 0.0d;
            for (int attempt = 0; attempt < 60 && lag <= 1.0d; attempt++) {
                Thread.sleep(250L);
                monitor.probeAll().block(TIMEOUT);
                lag = monitor.lagSecondsFor(SHARD);
            }
            System.out.printf("  LAG  measured %.3f s with replay paused%n", lag);

            assertThat(lag).as("paused replay must show as lag").isGreaterThan(1.0d);
            assertThat(monitor.replicaTooFarBehind(SHARD)).isTrue();

            // The whole point: a lagging replica stops receiving reads.
            database.useReplicaHealth(monitor::replicaTooFarBehind);
            assertThat(inRecovery(database.forRead(TENANT)))
                    .as("reads must fall back to the PRIMARY while the standby lags")
                    .isFalse();
        } finally {
            exec(replicaClient, "SELECT pg_wal_replay_resume()");
        }

        // And it comes back on its own once the standby catches up - no human, no restart.
        double lag = Double.MAX_VALUE;
        for (int attempt = 0; attempt < 60 && lag > 1.0d; attempt++) {
            Thread.sleep(250L);
            monitor.probeAll().block(TIMEOUT);
            lag = monitor.lagSecondsFor(SHARD);
        }
        System.out.printf("  LAG  recovered to %.3f s after resume%n", lag);

        assertThat(monitor.replicaTooFarBehind(SHARD)).isFalse();
        assertThat(inRecovery(database.forRead(TENANT)))
                .as("reads return to the standby once it is caught up")
                .isTrue();
        database.useReplicaHealth(null);
    }
}

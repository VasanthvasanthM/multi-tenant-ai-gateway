package io.vasanth.gateway.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.r2dbc.spi.ConnectionFactories;
import io.vasanth.gateway.common.shard.ShardId;
import io.vasanth.gateway.common.shard.ShardRouter;
import io.vasanth.gateway.common.tenant.TenantId;

/**
 * Routing across <b>two real databases</b>.
 *
 * <h2>Why this exists</h2>
 *
 * <p>The consistent-hash ring had 67 known-answer hash tests, rebalancing tests proving the
 * 1/n movement property, a migration CLI and a dual-write implementation - and every one of
 * them ran against a {@code TreeMap}. One Postgres was ever deployed, so the claim "this
 * shards" rested entirely on the arithmetic being right, with nothing demonstrating that
 * the arithmetic was ever connected to a second database.
 *
 * <p>This test connects two. Each container identifies itself in a {@code whoami} table, so
 * a routed client can be asked <em>which physical database am I talking to</em> and the
 * answer compared with what the ring predicted. That turns "the ring returns shard-1" into
 * "the row is in the second Postgres and is not in the first".
 *
 * <h2>Why the schema is one trivial table</h2>
 *
 * <p>The claim under test is routing, not DDL. Running the real Flyway migrations would
 * need the pgvector image twice and prove nothing further - {@code Tier2SemanticCacheIT}
 * already covers the real schema against one database.
 */
@Testcontainers
class TwoShardRoutingIT {

    /** Generous, because two containers start here on a machine that may be loaded. */
    private static final Duration STARTUP = Duration.ofMinutes(3);

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> SHARD_0 =
            new PostgreSQLContainer<>("postgres:17-alpine")
                    .withDatabaseName("shard0")
                    .withUsername("test")
                    .withPassword("test")
                    .withStartupTimeout(STARTUP);

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> SHARD_1 =
            new PostgreSQLContainer<>("postgres:17-alpine")
                    .withDatabaseName("shard1")
                    .withUsername("test")
                    .withPassword("test")
                    .withStartupTimeout(STARTUP);

    private static final ShardId ID_0 = ShardId.of("shard-0");
    private static final ShardId ID_1 = ShardId.of("shard-1");

    private ShardedDatabase database;

    /** Direct, unrouted handles, so each database can be inspected on its own. */
    private Map<ShardId, DatabaseClient> direct;

    private static DatabaseClient clientFor(PostgreSQLContainer<?> container) {
        return DatabaseClient.create(ConnectionFactories.get(String.format(
                "r2dbc:pool:postgresql://%s:%s@%s:%d/%s?initialSize=1&maxSize=4",
                container.getUsername(), container.getPassword(),
                container.getHost(), container.getFirstMappedPort(),
                container.getDatabaseName())));
    }

    @BeforeEach
    void setUp() {
        direct = new LinkedHashMap<>();
        direct.put(ID_0, clientFor(SHARD_0));
        direct.put(ID_1, clientFor(SHARD_1));

        direct.forEach((shard, client) -> {
            exec(client, "CREATE TABLE IF NOT EXISTS whoami (name TEXT PRIMARY KEY)");
            exec(client, "CREATE TABLE IF NOT EXISTS probe ("
                    + "tenant_id TEXT PRIMARY KEY, note TEXT NOT NULL)");
            exec(client, "DELETE FROM whoami");
            exec(client, "DELETE FROM probe");
            // Each database states its own identity. This is what lets a routed client be
            // asked which physical server answered.
            exec(client, "INSERT INTO whoami (name) VALUES ('" + shard.value() + "')");
        });

        database = new ShardedDatabase(
                ShardRouter.over(List.of(ID_0, ID_1)),
                Map.of(
                        ID_0, new ShardedDatabase.ShardClients(direct.get(ID_0), List.of()),
                        ID_1, new ShardedDatabase.ShardClients(direct.get(ID_1), List.of())));
    }

    private static void exec(DatabaseClient client, String sql) {
        client.sql(sql).fetch().rowsUpdated().block(TIMEOUT);
    }

    private static String whoami(DatabaseClient client) {
        return client.sql("SELECT name FROM whoami")
                .map(row -> row.get("name", String.class))
                .one()
                .block(TIMEOUT);
    }

    private static Long countIn(DatabaseClient client, String tenantId) {
        return client.sql("SELECT count(*) FROM probe WHERE tenant_id = :t")
                .bind("t", tenantId)
                .map(row -> row.get(0, Long.class))
                .one()
                .block(TIMEOUT);
    }

    private void write(String tenantId) {
        database.forWrite(TenantId.of(tenantId))
                .sql("INSERT INTO probe (tenant_id, note) VALUES (:t, 'routed')")
                .bind("t", tenantId)
                .fetch().rowsUpdated().block(TIMEOUT);
    }

    /** Tenant names that land on each shard, discovered from the ring itself. */
    private Map<ShardId, String> oneTenantPerShard() {
        Map<ShardId, String> found = new LinkedHashMap<>();
        for (int i = 0; i < 200 && found.size() < 2; i++) {
            String tenant = "tenant-" + i;
            found.putIfAbsent(database.shardOf(TenantId.of(tenant)), tenant);
        }
        assertThat(found).as("the ring must use both shards").hasSize(2);
        return found;
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("the two containers really are two databases")
    void theDatabasesAreDistinct() {
        // Guards every other assertion in this class. If both handles pointed at one
        // container, the isolation tests below would pass vacuously.
        assertThat(whoami(direct.get(ID_0))).isEqualTo("shard-0");
        assertThat(whoami(direct.get(ID_1))).isEqualTo("shard-1");
        assertThat(SHARD_0.getFirstMappedPort()).isNotEqualTo(SHARD_1.getFirstMappedPort());

        exec(direct.get(ID_0), "INSERT INTO probe (tenant_id, note) VALUES ('probe-0', 'x')");

        assertThat(countIn(direct.get(ID_0), "probe-0")).isEqualTo(1L);
        assertThat(countIn(direct.get(ID_1), "probe-0")).isZero();
    }

    @Test
    @DisplayName("a routed write lands in the database the ring named, and in no other")
    void writesLandOnTheOwningShard() {
        List<String> tenants = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tenants.add("tenant-" + i);
        }

        for (String tenant : tenants) {
            write(tenant);
        }

        for (String tenant : tenants) {
            ShardId owner = database.shardOf(TenantId.of(tenant));
            ShardId other = owner.equals(ID_0) ? ID_1 : ID_0;

            assertThat(countIn(direct.get(owner), tenant))
                    .as("%s should be in %s", tenant, owner)
                    .isEqualTo(1L);
            assertThat(countIn(direct.get(other), tenant))
                    .as("%s must NOT be in %s", tenant, other)
                    .isZero();
        }
    }

    @Test
    @DisplayName("both shards are actually used - the split is real, not nominal")
    void bothShardsAreUsed() {
        for (int i = 0; i < 20; i++) {
            write("tenant-" + i);
        }

        Long inZero = direct.get(ID_0).sql("SELECT count(*) FROM probe")
                .map(row -> row.get(0, Long.class)).one().block(TIMEOUT);
        Long inOne = direct.get(ID_1).sql("SELECT count(*) FROM probe")
                .map(row -> row.get(0, Long.class)).one().block(TIMEOUT);

        assertThat(inZero).isPositive();
        assertThat(inOne).isPositive();
        assertThat(inZero + inOne).isEqualTo(20L);
    }

    @Test
    @DisplayName("the routed client reports the physical server the ring predicted")
    void routedClientIsThePredictedServer() {
        oneTenantPerShard().forEach((shard, tenant) -> {
            // Not "the ring returned shard-1" but "the connection I was handed is talking
            // to the second Postgres".
            assertThat(whoami(database.forWrite(TenantId.of(tenant))))
                    .isEqualTo(shard.value());
            assertThat(whoami(database.forRead(TenantId.of(tenant))))
                    .isEqualTo(shard.value());
        });
    }

    @Test
    @DisplayName("a read for a tenant owned elsewhere finds nothing - shards are isolated")
    void shardsAreIsolated() {
        Map<ShardId, String> tenants = oneTenantPerShard();
        String onZero = tenants.get(ID_0);
        String onOne = tenants.get(ID_1);

        write(onZero);
        write(onOne);

        // Each tenant is visible through its own routed read, and absent from the other
        // database entirely - which is the property multi-tenancy actually depends on.
        assertThat(countIn(database.forRead(TenantId.of(onZero)), onZero)).isEqualTo(1L);
        assertThat(countIn(direct.get(ID_1), onZero)).isZero();

        assertThat(countIn(database.forRead(TenantId.of(onOne)), onOne)).isEqualTo(1L);
        assertThat(countIn(direct.get(ID_0), onOne)).isZero();
    }

    @Test
    @DisplayName("a dual-write migration writes to BOTH databases and still reads the source")
    void dualWriteReachesBothDatabases() {
        Map<ShardId, String> tenants = oneTenantPerShard();
        String tenant = tenants.get(ID_0);
        ShardId from = ID_0;
        ShardId to = ID_1;

        database.useMigrationState(id ->
                id.value().equals(tenant) ? MigrationState.dualWrite(from, to) : null);

        List<DatabaseClient> targets = database.forWriteAll(TenantId.of(tenant));
        assertThat(targets).hasSize(2);
        for (DatabaseClient target : targets) {
            target.sql("INSERT INTO probe (tenant_id, note) VALUES (:t, 'dual')")
                    .bind("t", tenant)
                    .fetch().rowsUpdated().block(TIMEOUT);
        }

        // The point of dual-write: the row exists in the destination before the ring has
        // been told anything, so the copy can run with no window where a write is lost.
        assertThat(countIn(direct.get(from), tenant)).isEqualTo(1L);
        assertThat(countIn(direct.get(to), tenant)).isEqualTo(1L);

        // And reads still come from the SOURCE while the destination is being filled.
        assertThat(whoami(database.forRead(TenantId.of(tenant)))).isEqualTo(from.value());
    }

    @Test
    @DisplayName("clearing the migration state hands routing back to the ring")
    void clearingTheStateRestoresTheRing() {
        Map<ShardId, String> tenants = oneTenantPerShard();
        String tenant = tenants.get(ID_0);

        database.useMigrationState(id -> MigrationState.dualWrite(ID_0, ID_1));
        assertThat(whoami(database.forRead(TenantId.of(tenant)))).isEqualTo("shard-0");

        database.useMigrationState(null);

        assertThat(whoami(database.forRead(TenantId.of(tenant))))
                .isEqualTo(database.shardOf(TenantId.of(tenant)).value());
    }

    @Test
    @DisplayName("a shard on the ring with no database client is refused at construction")
    void unbackedShardIsRefused() {
        // The failure this prevents is the worst kind: a tenant whose data silently has
        // nowhere to go, discovered on the first request rather than at startup.
        assertThatThrownBy(() -> new ShardedDatabase(
                ShardRouter.over(List.of(ID_0, ID_1, ShardId.of("shard-2"))),
                Map.of(ID_0, new ShardedDatabase.ShardClients(direct.get(ID_0), List.of()),
                        ID_1, new ShardedDatabase.ShardClients(direct.get(ID_1), List.of()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shard-2");
    }
}

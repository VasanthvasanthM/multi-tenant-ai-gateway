package io.vasanth.gateway.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * The copy and verify steps, against two real shards holding the real schema.
 *
 * <h2>What is being proven</h2>
 *
 * <p>That the two manual steps in the middle of a migration are now a tool, and that the
 * tool has the three properties an operator has to be able to rely on while traffic is
 * live:
 *
 * <ol>
 *   <li><b>Correct.</b> After a copy, a content checksum of both shards agrees - not just
 *       a row count, which two shards can satisfy while holding different rows.
 *   <li><b>Idempotent.</b> Running it twice does not duplicate anything, which matters
 *       because dual-write is placing rows on the target at the same time and
 *       {@code (tenant_id, cache_key)} has no unique constraint to fall back on.
 *   <li><b>Scoped.</b> It moves one tenant. Another tenant's rows on the same shard are
 *       not touched, because a migration moves one tenant at a time.
 * </ol>
 *
 * <p>The real migration runs this with dual-write already on, so new rows arrive on both
 * shards while the backlog is carried. The test simulates that directly: rows are placed
 * on the target before the copy, exactly as dual-write would, and the copy has to skip
 * them.
 */
@Testcontainers
class TenantMigrationToolIT {

    private static final Duration STARTUP = Duration.ofMinutes(3);
    private static final String VECTOR = "[" + "0.1,".repeat(383) + "0.1]";

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> SOURCE = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg17-trixie")
                    .asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("shard1")
            .withUsername("test")
            .withPassword("test")
            .withStartupTimeout(STARTUP);

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> TARGET = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg17-trixie")
                    .asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("shard4")
            .withUsername("test")
            .withPassword("test")
            .withStartupTimeout(STARTUP);

    private Connection source;
    private Connection target;

    @BeforeEach
    void setUp() throws SQLException {
        migrate(SOURCE);
        migrate(TARGET);

        source = connect(SOURCE);
        target = connect(TARGET);

        truncate(source);
        truncate(target);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (source != null) {
            source.close();
        }
        if (target != null) {
            target.close();
        }
    }

    private static void migrate(PostgreSQLContainer<?> container) {
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(),
                        container.getPassword())
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    private static Connection connect(PostgreSQLContainer<?> container) throws SQLException {
        return DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
    }

    private static void truncate(Connection connection) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("TRUNCATE prompt_cache")) {
            statement.executeUpdate();
        }
    }

    /** Writes one row exactly as {@code Tier2SemanticCache.store} would. */
    private static void insert(Connection connection, String tenant, int index)
            throws SQLException {

        String sql = """
                INSERT INTO prompt_cache (
                    tenant_id, cache_key, model_id, embedding_model, prompt_text,
                    embedding, response, prompt_tokens, completion_tokens, provider,
                    created_at, expires_at)
                VALUES (?, ?, 'gpt-4o-mini', 'all-MiniLM-L6-v2', ?,
                    CAST(? AS vector), ?, 22, 48, 'openai', ?, ?)
                """;
        Instant createdAt = Instant.parse("2026-12-01T10:00:00Z").plusSeconds(index);

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenant);
            statement.setString(2, String.format(Locale.ROOT, "%064x", index));
            statement.setString(3, "how do I reset my password, question " + index);
            statement.setString(4, VECTOR);
            statement.setString(5, "Use the forgot-password link, answer " + index);
            statement.setTimestamp(6, Timestamp.from(createdAt));
            statement.setTimestamp(7, Timestamp.from(createdAt.plusSeconds(86_400)));
            statement.executeUpdate();
        }
    }

    private static long count(Connection connection, String tenant) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*) FROM prompt_cache WHERE tenant_id = ?")) {
            statement.setString(1, tenant);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("an empty target does not match a populated source")
    void mismatchIsDetected() throws SQLException {
        for (int i = 0; i < 10; i++) {
            insert(source, "acme", i);
        }

        TenantMigrationTool.Fingerprint before =
                TenantMigrationTool.fingerprint(source, "acme");
        TenantMigrationTool.Fingerprint after =
                TenantMigrationTool.fingerprint(target, "acme");

        assertThat(before.rowCount()).isEqualTo(10L);
        assertThat(before.checksum()).isNotZero();
        assertThat(after).isEqualTo(new TenantMigrationTool.Fingerprint(0L, 0L));
        assertThat(before).isNotEqualTo(after);
    }

    @Test
    @DisplayName("after a copy the two shards agree on content, not merely on count")
    void copyMakesTheChecksumsAgree() throws SQLException {
        for (int i = 0; i < 50; i++) {
            insert(source, "acme", i);
        }

        TenantMigrationTool.CopyResult result =
                TenantMigrationTool.copy(source, target, "acme", 7);

        assertThat(result.examined()).isEqualTo(50L);
        assertThat(result.inserted()).isEqualTo(50L);
        assertThat(result.skipped()).isZero();

        // The checksum covers every content column including the embedding, so this is a
        // statement about the rows being the same rows - not about there being 50 of them.
        assertThat(TenantMigrationTool.fingerprint(target, "acme"))
                .isEqualTo(TenantMigrationTool.fingerprint(source, "acme"));
    }

    @Test
    @DisplayName("a second copy inserts nothing - safe to re-run after an interruption")
    void copyIsIdempotent() throws SQLException {
        for (int i = 0; i < 20; i++) {
            insert(source, "acme", i);
        }

        TenantMigrationTool.copy(source, target, "acme", 5);
        TenantMigrationTool.CopyResult second =
                TenantMigrationTool.copy(source, target, "acme", 5);

        assertThat(second.examined()).isEqualTo(20L);
        assertThat(second.inserted()).isZero();
        assertThat(second.skipped()).isEqualTo(20L);

        assertThat(count(target, "acme")).isEqualTo(20L);
        assertThat(TenantMigrationTool.fingerprint(target, "acme"))
                .isEqualTo(TenantMigrationTool.fingerprint(source, "acme"));
    }

    @Test
    @DisplayName("rows the dual-write already placed on the target are skipped, not doubled")
    void rowsAlreadyOnTheTargetAreSkipped() throws SQLException {
        for (int i = 0; i < 30; i++) {
            insert(source, "acme", i);
        }
        // Exactly what dual-write does while the backlog is being carried: the newest
        // rows are already on both shards. prompt_cache has no unique constraint on
        // (tenant_id, cache_key), so nothing in the schema would stop a second copy.
        for (int i = 25; i < 30; i++) {
            insert(target, "acme", i);
        }

        TenantMigrationTool.CopyResult result =
                TenantMigrationTool.copy(source, target, "acme", 10);

        assertThat(result.examined()).isEqualTo(30L);
        assertThat(result.inserted()).isEqualTo(25L);
        assertThat(result.skipped()).isEqualTo(5L);

        assertThat(count(target, "acme")).isEqualTo(30L);
        assertThat(TenantMigrationTool.fingerprint(target, "acme"))
                .isEqualTo(TenantMigrationTool.fingerprint(source, "acme"));
    }

    @Test
    @DisplayName("only the named tenant moves")
    void otherTenantsAreUntouched() throws SQLException {
        for (int i = 0; i < 10; i++) {
            insert(source, "acme", i);
            insert(source, "globex", i);
        }

        TenantMigrationTool.copy(source, target, "acme", 4);

        assertThat(count(target, "acme")).isEqualTo(10L);
        // A migration moves one tenant. Copying a neighbour would put rows on a shard the
        // ring does not route them to, and they would silently never be read again.
        assertThat(count(target, "globex")).isZero();
        assertThat(count(source, "globex")).isEqualTo(10L);
    }

    @Test
    @DisplayName("a tenant with no rows is a trivial match, not an error")
    void emptyTenantMatches() throws SQLException {
        TenantMigrationTool.CopyResult result =
                TenantMigrationTool.copy(source, target, "nobody", 10);

        assertThat(result.examined()).isZero();
        assertThat(TenantMigrationTool.fingerprint(target, "nobody"))
                .isEqualTo(TenantMigrationTool.fingerprint(source, "nobody"));
    }

    @Test
    @DisplayName("the checksum notices a single altered character in a response")
    void checksumCatchesContentDrift() throws SQLException {
        for (int i = 0; i < 10; i++) {
            insert(source, "acme", i);
        }
        TenantMigrationTool.copy(source, target, "acme", 10);
        assertThat(TenantMigrationTool.fingerprint(target, "acme"))
                .isEqualTo(TenantMigrationTool.fingerprint(source, "acme"));

        try (PreparedStatement statement = target.prepareStatement(
                "UPDATE prompt_cache SET response = response || '.' "
                        + "WHERE tenant_id = 'acme' AND cache_key = ?")) {
            statement.setString(1, String.format(Locale.ROOT, "%064x", 3));
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }

        // Row counts still agree. This is why a count is not a verification.
        assertThat(count(target, "acme")).isEqualTo(count(source, "acme"));
        assertThat(TenantMigrationTool.fingerprint(target, "acme"))
                .isNotEqualTo(TenantMigrationTool.fingerprint(source, "acme"));
    }

    @Test
    @DisplayName("the popularity counters are excluded, so a live cache still verifies")
    void hitCountersDoNotBreakVerification() throws SQLException {
        for (int i = 0; i < 10; i++) {
            insert(source, "acme", i);
        }
        TenantMigrationTool.copy(source, target, "acme", 10);

        // hit_count and last_hit_at move on their own while traffic is served, and the
        // two shards will never agree on them. Including them in the checksum would make
        // every verification of a live tenant fail.
        try (PreparedStatement statement = source.prepareStatement(
                "UPDATE prompt_cache SET hit_count = hit_count + 5, last_hit_at = now() "
                        + "WHERE tenant_id = 'acme'")) {
            statement.executeUpdate();
        }

        assertThat(TenantMigrationTool.fingerprint(target, "acme"))
                .isEqualTo(TenantMigrationTool.fingerprint(source, "acme"));
    }

    @Test
    @DisplayName("copying a database onto itself is refused")
    void sameDatabaseIsRefused() {
        // It would report a flawless no-op: every row already exists, so nothing is
        // inserted and the checksums match by definition.
        assertThatThrownBy(() -> TenantMigrationTool.parse(new String[] {
                "--tenant", "acme", "--from", "jdbc:postgresql://a/db",
                "--to", "jdbc:postgresql://a/db", "--user", "test"}))
                .isInstanceOf(TenantMigrationTool.UsageException.class)
                .hasMessageContaining("different databases");
    }
}

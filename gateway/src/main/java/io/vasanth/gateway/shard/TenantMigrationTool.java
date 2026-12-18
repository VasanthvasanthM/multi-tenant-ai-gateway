package io.vasanth.gateway.shard;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Locale;
import java.util.Objects;

/**
 * Copies and verifies one tenant's Tier-2 rows between two shards.
 *
 * <h2>The gap this fills</h2>
 *
 * <p>The migration mechanism was complete except for the part that moves the data.
 * {@code MigrationState} and {@code ShardedDatabase} kept both shards current and reads
 * pinned to the source; {@code ShardMigrationCli} said <em>which</em> tenants had to move.
 * The two steps in the middle - carry the backlog, then prove the two sides agree - were
 * "run a COPY and compare counts" in a runbook, by hand, with no tool and no definition of
 * what "agree" meant.
 *
 * <pre>
 *   export PGPASSWORD_FROM=...   # never on the command line: ps(1) shows that
 *   java -cp gateway.jar io.vasanth.gateway.shard.TenantMigrationTool \
 *        --tenant acme \
 *        --from jdbc:postgresql://pg-shard-1:5432/aigw \
 *        --to   jdbc:postgresql://pg-shard-4:5432/aigw \
 *        --user aigw --mode both
 * </pre>
 *
 * <h2>Why a command-line tool rather than an endpoint</h2>
 *
 * <p>It is an operator action taken a handful of times a year, and it needs direct database
 * credentials for two shards. Exposing that as an HTTP route on the data plane would add a
 * permanently reachable surface that can move a tenant's data, to save typing on something
 * that runs from a Job or a laptop with a port-forward.
 *
 * <h2>Idempotent, resumable, and safe to run while traffic is live</h2>
 *
 * <p>Every insert carries its own {@code NOT EXISTS} guard on {@code (tenant_id,
 * cache_key)}, so a row the dual-write already placed on the target is skipped rather than
 * duplicated. That matters more here than usual: {@code prompt_cache} has only a
 * <b>non-unique</b> index on {@code (tenant_id, cache_key)} - two concurrent misses are
 * allowed to store the same prompt twice - so {@code ON CONFLICT} is not available and a
 * naive copy would double every row the dual-write had already carried.
 *
 * <p>Progress is committed per batch and pagination is keyset-based on
 * {@code (cache_key, id)}, so an interrupted run can simply be run again.
 *
 * <h2>What "agree" means</h2>
 *
 * <p>A count is not a verification: two shards can hold the same number of different rows.
 * {@link #CHECKSUM_SQL} hashes the content of every row and sums the hashes, which is
 * order-independent, needs constant memory, and deliberately <b>excludes</b> three columns:
 *
 * <ul>
 *   <li>{@code id} - a per-shard {@code BIGSERIAL}; the same row has different ids on the
 *       two shards, which is also why the hit counter is matched on {@code cache_key};
 *   <li>{@code hit_count} and {@code last_hit_at} - popularity telemetry that moves on its
 *       own and would make the two sides disagree for a reason nobody should care about.
 * </ul>
 *
 * <p>Everything that constitutes the cached answer is included, the embedding among it.
 */
@SuppressWarnings("PMD.SystemPrintln")
public final class TenantMigrationTool {

    /** Rows per batch. Small enough that one transaction stays short on a busy shard. */
    private static final int DEFAULT_BATCH = 500;

    /**
     * Content columns only, hashed per row and summed.
     *
     * <p>{@code SUM} of per-row hashes rather than {@code md5(string_agg(...))}: the
     * aggregate form builds one string holding every row in memory, which at 12 million
     * rows is hundreds of megabytes on a database server, and it needs an ORDER BY to be
     * deterministic. Summing 32-bit hashes is order-independent and constant-memory.
     *
     * <p>{@code bit(32)::bigint} keeps each term under 2^32, so even 12 million rows cannot
     * approach the range of {@code bigint}.
     */
    private static final String CHECKSUM_SQL = """
            SELECT count(*) AS row_count,
                   COALESCE(SUM(('x' || substr(md5(
                       cache_key || '|' || model_id || '|' || embedding_model || '|'
                       || prompt_text || '|' || embedding::text || '|' || response || '|'
                       || prompt_tokens || '|' || completion_tokens || '|' || provider
                       || '|' || created_at || '|' || expires_at
                   ), 1, 8))::bit(32)::bigint), 0) AS checksum
              FROM prompt_cache
             WHERE tenant_id = ?
            """;

    /**
     * One page of the source, by keyset rather than OFFSET.
     *
     * <p>{@code (cache_key, id)} and not {@code cache_key} alone, because that index is not
     * unique: paging on a duplicated key would skip the duplicates. OFFSET would also be
     * correct and would re-scan everything it had already skipped on every page.
     */
    private static final String SELECT_PAGE_SQL = """
            SELECT cache_key, id, model_id, embedding_model, prompt_text,
                   embedding::text AS embedding, response, prompt_tokens,
                   completion_tokens, provider, created_at, expires_at
              FROM prompt_cache
             WHERE tenant_id = ?
               AND (cache_key, id) > (?, ?)
             ORDER BY cache_key, id
             LIMIT ?
            """;

    /**
     * Inserts one row unless the target already holds that cache key.
     *
     * <p>The guard is inside the statement rather than a separate SELECT, so a dual-write
     * landing between the check and the insert cannot produce a duplicate.
     */
    private static final String INSERT_SQL = """
            INSERT INTO prompt_cache (
                tenant_id, cache_key, model_id, embedding_model, prompt_text,
                embedding, response, prompt_tokens, completion_tokens, provider,
                created_at, expires_at)
            SELECT ?, ?, ?, ?, ?, CAST(? AS vector), ?, ?, ?, ?, ?, ?
             WHERE NOT EXISTS (
                   SELECT 1 FROM prompt_cache
                    WHERE tenant_id = ? AND cache_key = ?)
            """;

    private TenantMigrationTool() {
        // entry point only
    }

    /** What one side of the comparison holds. */
    public record Fingerprint(long rowCount, long checksum) {

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "%d rows, checksum %d", rowCount, checksum);
        }
    }

    /** The outcome of a copy. */
    public record CopyResult(long examined, long inserted, long skipped) {

        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                    "%d examined, %d inserted, %d already present",
                    examined, inserted, skipped);
        }
    }

    // ------------------------------------------------------------------
    // The two operations
    // ------------------------------------------------------------------

    /** Hashes one tenant's rows on one shard. */
    public static Fingerprint fingerprint(Connection connection, String tenant)
            throws SQLException {

        try (PreparedStatement statement = connection.prepareStatement(CHECKSUM_SQL)) {
            statement.setString(1, tenant);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return new Fingerprint(0L, 0L);
                }
                return new Fingerprint(rows.getLong("row_count"), rows.getLong("checksum"));
            }
        }
    }

    /**
     * Copies one tenant's rows from {@code source} to {@code target}.
     *
     * <p>Commits per batch, so an interrupted run leaves the target with a prefix of the
     * data rather than nothing, and running it again continues rather than restarts.
     */
    public static CopyResult copy(
            Connection source, Connection target, String tenant, int batchSize)
            throws SQLException {

        Objects.requireNonNull(tenant, "tenant must not be null");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1: " + batchSize);
        }

        boolean previousAutoCommit = target.getAutoCommit();
        target.setAutoCommit(false);

        // The keyset cursor. The empty string sorts before every real key, and id 0 before
        // every real id, so this starts at the beginning without a special first case.
        String lastKey = "";
        long lastId = 0L;
        long examined = 0L;
        long inserted = 0L;

        try {
            while (true) {
                int inPage = 0;

                try (PreparedStatement page = source.prepareStatement(SELECT_PAGE_SQL)) {
                    page.setString(1, tenant);
                    page.setString(2, lastKey);
                    page.setLong(3, lastId);
                    page.setInt(4, batchSize);

                    try (ResultSet rows = page.executeQuery();
                            PreparedStatement insert = target.prepareStatement(INSERT_SQL)) {

                        while (rows.next()) {
                            inPage++;
                            lastKey = rows.getString("cache_key");
                            lastId = rows.getLong("id");

                            bind(insert, tenant, rows);
                            inserted += insert.executeUpdate();
                        }
                    }
                }

                target.commit();
                examined += inPage;

                if (inPage < batchSize) {
                    break;
                }
                System.out.printf(Locale.ROOT, "  ... %d rows examined%n", examined);
            }
        } catch (SQLException | RuntimeException e) {
            target.rollback();
            throw e;
        } finally {
            target.setAutoCommit(previousAutoCommit);
        }

        return new CopyResult(examined, inserted, examined - inserted);
    }

    private static void bind(PreparedStatement insert, String tenant, ResultSet row)
            throws SQLException {

        String cacheKey = row.getString("cache_key");
        Timestamp createdAt = row.getTimestamp("created_at");
        Timestamp expiresAt = row.getTimestamp("expires_at");

        insert.setString(1, tenant);
        insert.setString(2, cacheKey);
        insert.setString(3, row.getString("model_id"));
        insert.setString(4, row.getString("embedding_model"));
        insert.setString(5, row.getString("prompt_text"));
        // The vector arrives as its text form and goes back through CAST(? AS vector), so
        // the tool needs no pgvector-aware driver.
        insert.setString(6, row.getString("embedding"));
        insert.setString(7, row.getString("response"));
        insert.setLong(8, row.getLong("prompt_tokens"));
        insert.setLong(9, row.getLong("completion_tokens"));
        insert.setString(10, row.getString("provider"));
        // created_at is carried across deliberately: it is what the TTL sweep and the
        // indexer's age ordering read, so re-stamping it with now() would make every
        // migrated row look brand new and immune to eviction.
        insert.setTimestamp(11, createdAt);
        insert.setTimestamp(12, expiresAt);
        insert.setString(13, tenant);
        insert.setString(14, cacheKey);
    }

    // ------------------------------------------------------------------
    // Command line
    // ------------------------------------------------------------------

    /** Parsed arguments. */
    record Options(String tenant, String from, String to, String user,
            String fromPasswordEnv, String toPasswordEnv, Mode mode, int batchSize) {
    }

    /** What to do. */
    enum Mode { VERIFY, COPY, BOTH }

    static Options parse(String[] args) {
        String tenant = null;
        String from = null;
        String to = null;
        String user = null;
        String fromPasswordEnv = "PGPASSWORD_FROM";
        String toPasswordEnv = "PGPASSWORD_TO";
        Mode mode = Mode.VERIFY;
        int batchSize = DEFAULT_BATCH;

        int cursor = 0;
        while (cursor < args.length) {
            String flag = args[cursor];
            switch (flag) {
                case "--tenant" -> tenant = valueOf(args, ++cursor, flag);
                case "--from" -> from = valueOf(args, ++cursor, flag);
                case "--to" -> to = valueOf(args, ++cursor, flag);
                case "--user" -> user = valueOf(args, ++cursor, flag);
                case "--from-password-env" ->
                        fromPasswordEnv = valueOf(args, ++cursor, flag);
                case "--to-password-env" -> toPasswordEnv = valueOf(args, ++cursor, flag);
                case "--batch" -> batchSize = Integer.parseInt(valueOf(args, ++cursor, flag));
                case "--mode" -> mode = Mode.valueOf(
                        valueOf(args, ++cursor, flag).toUpperCase(Locale.ROOT));
                default -> throw new UsageException("unknown argument: " + flag);
            }
            cursor++;
        }

        if (tenant == null || from == null || to == null || user == null) {
            throw new UsageException("--tenant, --from, --to and --user are all required");
        }
        if (from.equals(to)) {
            // Would copy a tenant onto itself: every row already exists, so it would
            // report a successful no-op while the operator believed data had moved.
            throw new UsageException("--from and --to must be different databases");
        }
        return new Options(tenant, from, to, user,
                fromPasswordEnv, toPasswordEnv, mode, batchSize);
    }

    private static String valueOf(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new UsageException(flag + " needs a value");
        }
        return args[index];
    }

    /** A usage error, thrown rather than exiting, so every path here is testable. */
    static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    static int run(String[] args) throws SQLException {
        Options options = parse(args);

        String fromPassword = password(options.fromPasswordEnv());
        String toPassword = password(options.toPasswordEnv());

        try (Connection source = DriverManager.getConnection(
                        options.from(), options.user(), fromPassword);
                Connection target = DriverManager.getConnection(
                        options.to(), options.user(), toPassword)) {

            System.out.printf("tenant %s%n", options.tenant());
            System.out.printf("  from %s%n", options.from());
            System.out.printf("  to   %s%n", options.to());
            System.out.println();

            if (options.mode() != Mode.VERIFY) {
                System.out.println("copying:");
                CopyResult result = copy(source, target, options.tenant(),
                        options.batchSize());
                System.out.printf("  %s%n%n", result);
            }

            Fingerprint before = fingerprint(source, options.tenant());
            Fingerprint after = fingerprint(target, options.tenant());

            System.out.printf("source: %s%n", before);
            System.out.printf("target: %s%n", after);
            System.out.println();

            if (before.equals(after)) {
                System.out.println("MATCH - the target holds the same rows as the source.");
                System.out.println("It is now safe to clear the migration state:");
                System.out.printf("  redis> HDEL gateway:migrating %s%n", options.tenant());
                return 0;
            }

            // Non-zero, so a CI job or a shell script notices without parsing stdout.
            System.out.println("MISMATCH - do NOT clear the migration state.");
            System.out.printf("  row difference      %d%n",
                    after.rowCount() - before.rowCount());
            System.out.println("  Re-run with --mode copy; it is idempotent. A persistent");
            System.out.println("  mismatch means rows are being written to the target that");
            System.out.println("  the source never had, which dual-write cannot produce.");
            return 2;
        }
    }

    private static String password(String variable) {
        String value = System.getenv(variable);
        if (value == null || value.isBlank()) {
            throw new UsageException("environment variable " + variable + " is not set");
        }
        return value;
    }

    @SuppressWarnings("PMD.DoNotTerminateVM")
    public static void main(String[] args) throws SQLException {
        try {
            int exitCode = run(args);
            if (exitCode != 0) {
                System.exit(exitCode);
            }
        } catch (UsageException usage) {
            System.err.println("error: " + usage.getMessage());
            System.err.println();
            System.err.println("usage: TenantMigrationTool --tenant acme "
                    + "--from <jdbc-url> --to <jdbc-url> --user <user> "
                    + "[--mode verify|copy|both] [--batch 500] "
                    + "[--from-password-env PGPASSWORD_FROM] "
                    + "[--to-password-env PGPASSWORD_TO]");
            System.exit(1);
        }
    }
}

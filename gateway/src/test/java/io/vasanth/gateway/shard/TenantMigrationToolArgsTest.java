package io.vasanth.gateway.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Argument handling for the migration tool.
 *
 * <p>The part of a command-line tool most likely to be wrong, and the part most likely to
 * have no tests - because the error paths used to call {@code System.exit}, which takes the
 * test JVM down with it. {@code parse} throws instead, and {@code System.exit} appears only
 * in {@code main}.
 */
class TenantMigrationToolArgsTest {

    private static final String[] MINIMAL = {
            "--tenant", "acme",
            "--from", "jdbc:postgresql://pg-1/aigw",
            "--to", "jdbc:postgresql://pg-4/aigw",
            "--user", "aigw"};

    @Test
    @DisplayName("the minimal invocation verifies rather than copies")
    void defaultsToVerify() {
        TenantMigrationTool.Options options = TenantMigrationTool.parse(MINIMAL);

        // Verify is the safe default: a tool that moved data when invoked with no --mode
        // would be a trap.
        assertThat(options.mode()).isEqualTo(TenantMigrationTool.Mode.VERIFY);
        assertThat(options.tenant()).isEqualTo("acme");
        assertThat(options.batchSize()).isEqualTo(500);
        assertThat(options.fromPasswordEnv()).isEqualTo("PGPASSWORD_FROM");
        assertThat(options.toPasswordEnv()).isEqualTo("PGPASSWORD_TO");
    }

    @Test
    @DisplayName("every flag is honoured")
    void allFlagsParse() {
        TenantMigrationTool.Options options = TenantMigrationTool.parse(new String[] {
                "--tenant", "globex",
                "--from", "jdbc:postgresql://a/db",
                "--to", "jdbc:postgresql://b/db",
                "--user", "ops",
                "--mode", "both",
                "--batch", "25",
                "--from-password-env", "SRC_PW",
                "--to-password-env", "DST_PW"});

        assertThat(options.tenant()).isEqualTo("globex");
        assertThat(options.mode()).isEqualTo(TenantMigrationTool.Mode.BOTH);
        assertThat(options.batchSize()).isEqualTo(25);
        assertThat(options.fromPasswordEnv()).isEqualTo("SRC_PW");
        assertThat(options.toPasswordEnv()).isEqualTo("DST_PW");
    }

    @Test
    @DisplayName("the mode is case-insensitive")
    void modeIsCaseInsensitive() {
        assertThat(TenantMigrationTool.parse(withMode("COPY")).mode())
                .isEqualTo(TenantMigrationTool.Mode.COPY);
        assertThat(TenantMigrationTool.parse(withMode("copy")).mode())
                .isEqualTo(TenantMigrationTool.Mode.COPY);
    }

    private static String[] withMode(String mode) {
        return new String[] {
                "--tenant", "acme", "--from", "jdbc:postgresql://a/db",
                "--to", "jdbc:postgresql://b/db", "--user", "u", "--mode", mode};
    }

    @Test
    @DisplayName("each required flag is named when it is missing")
    void missingRequiredFlags() {
        assertThatThrownBy(() -> TenantMigrationTool.parse(new String[] {"--tenant", "acme"}))
                .isInstanceOf(TenantMigrationTool.UsageException.class)
                .hasMessageContaining("required");
    }

    @Test
    @DisplayName("a flag with no value is refused rather than read off the end")
    void flagWithoutValue() {
        assertThatThrownBy(() -> TenantMigrationTool.parse(new String[] {"--tenant"}))
                .isInstanceOf(TenantMigrationTool.UsageException.class)
                .hasMessageContaining("--tenant needs a value");
    }

    @Test
    @DisplayName("an unknown flag is refused, not ignored")
    void unknownFlag() {
        // Silently ignoring it is how an operator ends up believing --dry-run was honoured.
        assertThatThrownBy(() -> TenantMigrationTool.parse(new String[] {"--dry-run"}))
                .isInstanceOf(TenantMigrationTool.UsageException.class)
                .hasMessageContaining("unknown argument: --dry-run");
    }

    @Test
    @DisplayName("source and target must differ")
    void sameUrlIsRefused() {
        assertThatThrownBy(() -> TenantMigrationTool.parse(new String[] {
                "--tenant", "acme", "--from", "jdbc:postgresql://a/db",
                "--to", "jdbc:postgresql://a/db", "--user", "u"}))
                .isInstanceOf(TenantMigrationTool.UsageException.class)
                .hasMessageContaining("different databases");
    }

    @Test
    @DisplayName("a batch size below one is refused by the copy itself")
    void batchSizeIsValidatedWhereItIsUsed() {
        // Validated at the point of use rather than only at parse time, because copy() is
        // a public API that other code - and tests - call directly.
        assertThatThrownBy(() ->
                TenantMigrationTool.copy(null, null, "acme", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batchSize");
    }

    @Test
    @DisplayName("an unparseable batch size is a usage error")
    void nonNumericBatch() {
        assertThatThrownBy(() -> TenantMigrationTool.parse(new String[] {
                "--tenant", "acme", "--from", "a", "--to", "b", "--user", "u",
                "--batch", "lots"}))
                .isInstanceOf(NumberFormatException.class);
    }
}

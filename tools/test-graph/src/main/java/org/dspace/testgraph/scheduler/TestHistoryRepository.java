package org.dspace.testgraph.scheduler;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * SQLite-backed persistent execution history, independent from the impact
 * index (SPEC §7: history must not live inside {@code impact-index.sqlite}).
 *
 * <p>The schema is versioned with SQLite's {@code PRAGMA user_version} and
 * migrated forward one version at a time; opening a database written by a
 * newer, unknown schema fails instead of guessing. Migrations are additive:
 * each version only creates new tables/indexes.</p>
 *
 * <p>Executions are upserted by {@code execution_id}, so replaying the same
 * report is idempotent. Aggregates in {@link #history(String, String)} consider
 * completed executions only and average durations over the most recent
 * {@code rollingWindow} executions.</p>
 *
 * <p><strong>Retention.</strong> Saving never deletes: retention is
 * caller-owned. A recommended policy is to prune after each history import,
 * keeping a bounded number of recent executions per test
 * ({@link #pruneKeepingMostRecent(int)}) and dropping rows outside the
 * reporting horizon ({@link #pruneOlderThan(java.time.Instant)}).
 * {@link #prune(int, java.time.Instant)} applies both bounds in one
 * transaction and is what {@link RetentionPolicy} uses, so a failed age delete
 * cannot leave the size delete committed. All methods are idempotent and
 * return the number of deleted rows.</p>
 *
 * <p>A repository owns one JDBC connection and serializes access to it; it is
 * safe to share between threads. Aggregates are read with a single SQL
 * statement, so a concurrent commit cannot produce a mixed snapshot; SQLite's
 * own locking (with the configured busy timeout) still governs writes.
 * Instances must be closed with {@link #close()}.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class TestHistoryRepository implements TestHistorySource, AutoCloseable {

    /** Schema version this code knows how to read and write. */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    /** Number of most recent executions used by the rolling duration average. */
    public static final int DEFAULT_ROLLING_WINDOW = 10;

    private static final String JDBC_PREFIX = "jdbc:sqlite:";

    private static final String EXECUTION_COLUMNS =
            "execution_id, commit_sha, module, test_class, test_type, status, duration_ms, executed_at";

    private static final String COMPLETED_FILTER = "status IN ('DONE', 'FAILED')";

    private static final List<Migration> MIGRATIONS = List.of(new Migration(
            1,
            "test execution history",
            List.of(
                    """
                    CREATE TABLE IF NOT EXISTS test_execution (
                        execution_id TEXT PRIMARY KEY,
                        commit_sha   TEXT NOT NULL,
                        module       TEXT NOT NULL,
                        test_class   TEXT NOT NULL,
                        test_type    TEXT NOT NULL,
                        status       TEXT NOT NULL,
                        duration_ms  INTEGER NOT NULL CHECK (duration_ms >= 0),
                        executed_at  INTEGER NOT NULL
                    )
                    """,
                    """
                    CREATE INDEX IF NOT EXISTS idx_test_execution_identity_time
                        ON test_execution (module, test_class, executed_at)
                    """)));

    private final Connection connection;
    private final int rollingWindow;

    public TestHistoryRepository(Path databaseFile) {
        this(databaseFile, DEFAULT_ROLLING_WINDOW);
    }

    public TestHistoryRepository(Path databaseFile, int rollingWindow) {
        this(open(databaseFile, rollingWindow), rollingWindow);
    }

    private static Connection open(Path databaseFile, int rollingWindow) {
        Objects.requireNonNull(databaseFile, "databaseFile must not be null");
        if (rollingWindow < 1) {
            throw new IllegalArgumentException("rollingWindow must be >= 1");
        }
        try {
            Class.forName("org.sqlite.JDBC");
            return DriverManager.getConnection(JDBC_PREFIX + databaseFile.toAbsolutePath());
        } catch (SQLException | ClassNotFoundException e) {
            throw new IllegalStateException(
                    "Cannot open test history database " + databaseFile, e);
        }
    }

    /**
     * Builds a repository on an existing connection. The repository takes
     * ownership and closes it. Package-private test seam, not public API.
     */
    TestHistoryRepository(Connection connection, int rollingWindow) {
        Objects.requireNonNull(connection, "connection must not be null");
        if (rollingWindow < 1) {
            throw new IllegalArgumentException("rollingWindow must be >= 1");
        }
        this.rollingWindow = rollingWindow;
        this.connection = connection;
        try {
            configure();
            migrate();
        } catch (SQLException | RuntimeException e) {
            closeQuietly(connection);
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Cannot initialise test history database", e);
        }
    }

    private void configure() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 5000");
        }
    }

    private void migrate() throws SQLException {
        int version = readUserVersion();
        if (version > CURRENT_SCHEMA_VERSION) {
            throw new IllegalStateException(
                    "History schema version " + version + " is newer than supported version "
                            + CURRENT_SCHEMA_VERSION);
        }
        for (Migration migration : MIGRATIONS) {
            if (migration.version() > version) {
                apply(migration);
            }
        }
    }

    private void apply(Migration migration) throws SQLException {
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            for (String sql : migration.statements()) {
                statement.execute(sql);
            }
            // user_version is an integer literal from a constant, never user input.
            statement.execute("PRAGMA user_version = " + migration.version());
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    private int readUserVersion() throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            result.next();
            return result.getInt(1);
        }
    }

    /** Current schema version of the opened database. */
    public synchronized int schemaVersion() {
        try {
            return readUserVersion();
        } catch (SQLException e) {
            throw failure("read the history schema version", e);
        }
    }

    public int rollingWindow() {
        return rollingWindow;
    }

    /**
     * Inserts an execution or replaces the row with the same
     * {@link TestExecution#executionId()}.
     */
    public synchronized void save(TestExecution execution) {
        Objects.requireNonNull(execution, "execution must not be null");
        String sql = "INSERT INTO test_execution (" + EXECUTION_COLUMNS + ") "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT(execution_id) DO UPDATE SET "
                + "commit_sha = excluded.commit_sha, module = excluded.module, "
                + "test_class = excluded.test_class, test_type = excluded.test_type, "
                + "status = excluded.status, duration_ms = excluded.duration_ms, "
                + "executed_at = excluded.executed_at";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, execution.executionId());
            statement.setString(2, execution.commitSha());
            statement.setString(3, execution.module());
            statement.setString(4, execution.testClass());
            statement.setString(5, execution.testType().name());
            statement.setString(6, execution.status().name());
            statement.setLong(7, execution.durationMs());
            statement.setLong(8, execution.executedAt().toEpochMilli());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw failure("save execution " + execution.executionId(), e);
        }
    }

    /**
     * All stored executions of a test, oldest first; ties are broken by
     * execution id so the order is deterministic.
     */
    public synchronized List<TestExecution> executions(String module, String testClass) {
        requireIdentity(module, testClass);
        String sql = "SELECT " + EXECUTION_COLUMNS + " FROM test_execution "
                + "WHERE module = ? AND test_class = ? "
                + "ORDER BY executed_at ASC, execution_id ASC";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, module);
            statement.setString(2, testClass);
            try (ResultSet result = statement.executeQuery()) {
                List<TestExecution> executions = new ArrayList<>();
                while (result.next()) {
                    executions.add(readExecution(result));
                }
                return List.copyOf(executions);
            }
        } catch (SQLException e) {
            throw failure("read executions of " + module + "/" + testClass, e);
        }
    }

    /** All stored executions of one identity, oldest first. */
    public synchronized List<TestExecution> executions(TestIdentity identity) {
        Objects.requireNonNull(identity, "identity must not be null");
        return executions(identity.module(), identity.testClass());
    }

    /**
     * Aggregated history of a test, or empty when it has no completed
     * execution yet.
     *
     * <p>Every value (counts, rolling average, latest status) comes from a
     * single SQL statement, so a concurrent commit cannot interleave between
     * the reads and produce a mixed snapshot.</p>
     */
    public synchronized Optional<TestHistory> history(String module, String testClass) {
        requireIdentity(module, testClass);
        String sql = "WITH completed AS ("
                + "SELECT execution_id, status, duration_ms, executed_at "
                + "FROM test_execution WHERE module = ? AND test_class = ? AND "
                + COMPLETED_FILTER + "), "
                + "aggregate AS ("
                + "SELECT COUNT(*) AS execution_count, "
                + "COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) "
                + "AS failure_count, "
                + "MAX(executed_at) AS last_execution, "
                + "MAX(CASE WHEN status = 'FAILED' THEN executed_at END) AS last_failure "
                + "FROM completed), "
                + "rolling AS ("
                + "SELECT AVG(duration_ms) AS average_duration FROM ("
                + "SELECT duration_ms FROM completed "
                + "ORDER BY executed_at DESC, execution_id DESC LIMIT ?)), "
                + "latest AS ("
                + "SELECT execution_id, status FROM completed "
                + "ORDER BY executed_at DESC, execution_id DESC LIMIT 1) "
                + "SELECT execution_count, failure_count, last_execution, last_failure, "
                + "average_duration, latest.execution_id, latest.status "
                + "FROM aggregate, rolling, latest";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, module);
            statement.setString(2, testClass);
            statement.setInt(3, rollingWindow);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                int executionCount = result.getInt(1);
                int failureCount = result.getInt(2);
                Instant lastExecution = Instant.ofEpochMilli(result.getLong(3));
                long lastFailureMillis = result.getLong(4);
                Instant lastFailure = result.wasNull()
                        ? null
                        : Instant.ofEpochMilli(lastFailureMillis);
                double averageDuration = result.getDouble(5);
                String latestExecutionId = result.getString(6);
                ExecutionState lastStatus =
                        parseStatus(latestExecutionId, result.getString(7));
                return Optional.of(new TestHistory(
                        module,
                        testClass,
                        executionCount,
                        failureCount,
                        averageDuration,
                        lastExecution,
                        lastFailure,
                        lastStatus));
            }
        } catch (SQLException e) {
            throw failure("read history of " + module + "/" + testClass, e);
        }
    }

    public synchronized Optional<TestHistory> history(TestIdentity identity) {
        Objects.requireNonNull(identity, "identity must not be null");
        return history(identity.module(), identity.testClass());
    }

    /**
     * Keeps at most {@code keepPerTest} executions for each test identity,
     * deleting the oldest ones; ties in time keep the greater execution id,
     * matching {@link #executions(String, String)}.
     *
     * @param keepPerTest maximum retained executions per {@code (module, testClass)}
     * @return number of deleted rows
     */
    public synchronized int pruneKeepingMostRecent(int keepPerTest) {
        if (keepPerTest < 1) {
            throw new IllegalArgumentException("keepPerTest must be >= 1");
        }
        try {
            return deleteKeepingMostRecent(keepPerTest);
        } catch (SQLException e) {
            throw failure("prune history to " + keepPerTest + " executions per test", e);
        }
    }

    /**
     * Deletes executions strictly older than {@code cutoff}.
     *
     * <p>A cutoff outside the epoch-millis range saturates: rows are stored as
     * milliseconds, so an earlier cutoff deletes nothing and a later one
     * deletes everything.</p>
     *
     * @param cutoff exclusive age boundary
     * @return number of deleted rows
     */
    public synchronized int pruneOlderThan(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff must not be null");
        try {
            return deleteOlderThan(epochMilli(cutoff));
        } catch (SQLException e) {
            throw failure("prune history older than " + cutoff, e);
        }
    }

    /**
     * Applies both retention bounds in a single transaction: either both
     * deletes commit or neither does. This is the operation behind
     * {@link RetentionPolicy#applyTo(TestHistoryRepository, Instant)}.
     *
     * @param keepPerTest maximum retained executions per test identity
     * @param cutoff      exclusive age boundary
     * @return number of deleted rows
     */
    public synchronized int prune(int keepPerTest, Instant cutoff) {
        if (keepPerTest < 1) {
            throw new IllegalArgumentException("keepPerTest must be >= 1");
        }
        Objects.requireNonNull(cutoff, "cutoff must not be null");
        long cutoffMillis = epochMilli(cutoff);
        boolean previousAutoCommit;
        try {
            previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            throw failure("start the retention transaction", e);
        }
        try {
            int deleted = deleteKeepingMostRecent(keepPerTest);
            deleted += deleteOlderThan(cutoffMillis);
            connection.commit();
            return deleted;
        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                e.addSuppressed(rollbackFailure);
            }
            throw failure("prune history in one transaction", e);
        } finally {
            try {
                connection.setAutoCommit(previousAutoCommit);
            } catch (SQLException ignored) {
                // The prune already succeeded or failed; autocommit restoration
                // cannot change its outcome and the connection is unusable anyway.
            }
        }
    }

    private int deleteKeepingMostRecent(int keepPerTest) throws SQLException {
        String sql = "DELETE FROM test_execution WHERE execution_id IN ("
                + "SELECT execution_id FROM ("
                + "SELECT execution_id, ROW_NUMBER() OVER ("
                + "PARTITION BY module, test_class "
                + "ORDER BY executed_at DESC, execution_id DESC) AS rn "
                + "FROM test_execution) WHERE rn > ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, keepPerTest);
            return statement.executeUpdate();
        }
    }

    private int deleteOlderThan(long cutoffMillis) throws SQLException {
        String sql = "DELETE FROM test_execution WHERE executed_at < ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, cutoffMillis);
            return statement.executeUpdate();
        }
    }

    /** Epoch millis, saturated when the instant is outside the long range. */
    static long epochMilli(Instant instant) {
        try {
            return instant.toEpochMilli();
        } catch (ArithmeticException overflow) {
            return instant.isBefore(Instant.EPOCH) ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    private static TestExecution readExecution(ResultSet result) throws SQLException {
        String executionId = result.getString("execution_id");
        return new TestExecution(
                executionId,
                result.getString("commit_sha"),
                result.getString("module"),
                result.getString("test_class"),
                parseTestType(executionId, result.getString("test_type")),
                parseStatus(executionId, result.getString("status")),
                result.getLong("duration_ms"),
                Instant.ofEpochMilli(result.getLong("executed_at")));
    }

    private static TestType parseTestType(String executionId, String value) {
        try {
            return TestType.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw corruptEnum(executionId, "test_type", value, e);
        }
    }

    private static ExecutionState parseStatus(String executionId, String value) {
        try {
            return ExecutionState.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw corruptEnum(executionId, "status", value, e);
        }
    }

    private static IllegalStateException corruptEnum(
            String executionId, String column, String value, IllegalArgumentException cause) {
        return new IllegalStateException(
                "Corrupt test_execution row '" + executionId + "': unknown " + column
                        + " '" + value + "'",
                cause);
    }

    private static void requireIdentity(String module, String testClass) {
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testClass, "testClass must not be null");
    }

    @Override
    public synchronized void close() {
        try {
            if (!connection.isClosed()) {
                connection.close();
            }
        } catch (SQLException e) {
            throw failure("close the history database", e);
        }
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // The original failure is more useful than a close failure.
        }
    }

    private static IllegalStateException failure(String action, SQLException cause) {
        return new IllegalStateException("Failed to " + action + ": " + cause.getMessage(), cause);
    }

    private record Migration(int version, String description, List<String> statements) {
    }
}

package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestHistoryRepositoryTest {

    private static final String MODULE = "dspace-api";
    private static final String TEST_CLASS = "org.dspace.content.ItemServiceTest";
    private static final Instant T0 = Instant.parse("2026-01-10T09:00:00Z");

    @TempDir
    Path tempDir;

    private static TestExecution execution(
            String id, ExecutionState status, long durationMs, Instant executedAt) {
        return new TestExecution(
                id, "commit-" + id, MODULE, TEST_CLASS, TestType.UNIT, status, durationMs, executedAt);
    }

    private static TestExecution passed(String id, long durationMs, Instant at) {
        return execution(id, ExecutionState.DONE, durationMs, at);
    }

    private static TestExecution failed(String id, long durationMs, Instant at) {
        return execution(id, ExecutionState.FAILED, durationMs, at);
    }

    @Test
    void emptyHistoryHasNoAggregates() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            assertEquals(Optional.empty(), repository.history(MODULE, TEST_CLASS));
            assertEquals(List.of(), repository.executions(MODULE, TEST_CLASS));
        }
    }

    @Test
    void savesAndReadsOneExecution() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            TestExecution execution = failed("e1", 750L, T0);
            repository.save(execution);

            assertEquals(List.of(execution), repository.executions(MODULE, TEST_CLASS));

            TestHistory history = repository.history(MODULE, TEST_CLASS).orElseThrow();
            assertEquals(1, history.executionCount());
            assertEquals(1, history.failureCount());
            assertEquals(750.0, history.averageDurationMs());
            assertEquals(T0, history.lastExecution());
            assertEquals(T0, history.lastFailure());
        }
    }

    @Test
    void upsertReplacesAnExecutionWithTheSameId() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(passed("e1", 100L, T0));
            repository.save(passed("e1", 400L, T0.plusSeconds(60)));

            List<TestExecution> executions = repository.executions(MODULE, TEST_CLASS);
            assertEquals(1, executions.size());
            assertEquals(400L, executions.get(0).durationMs());
            assertEquals(T0.plusSeconds(60), executions.get(0).executedAt());
        }
    }

    @Test
    void repeatedFailuresAggregateIntoHistory() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(failed("e1", 100L, T0));
            repository.save(passed("e2", 300L, T0.plusSeconds(10)));
            repository.save(failed("e3", 200L, T0.plusSeconds(20)));

            TestHistory history = repository.history(MODULE, TEST_CLASS).orElseThrow();
            assertEquals(3, history.executionCount());
            assertEquals(2, history.failureCount());
            assertEquals(2.0 / 3.0, history.failureFrequency(), 1e-12);
            assertEquals(200.0, history.averageDurationMs());
            assertEquals(T0.plusSeconds(20), history.lastExecution());
            assertEquals(T0.plusSeconds(20), history.lastFailure());
        }
    }

    @Test
    void averageDurationIsRollingOverTheMostRecentWindow() throws Exception {
        try (TestHistoryRepository repository =
                new TestHistoryRepository(tempDir.resolve("history.db"), 2)) {
            repository.save(passed("e1", 100L, T0));
            repository.save(passed("e2", 200L, T0.plusSeconds(1)));
            repository.save(passed("e3", 300L, T0.plusSeconds(2)));
            repository.save(passed("e4", 400L, T0.plusSeconds(3)));

            TestHistory history = repository.history(MODULE, TEST_CLASS).orElseThrow();
            assertEquals(4, history.executionCount());
            assertEquals(350.0, history.averageDurationMs());
        }
    }

    @Test
    void ordersExecutionsOldestFirstAndBreaksTiesByExecutionId() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(passed("e3", 30L, T0.plusSeconds(2)));
            repository.save(passed("e1", 10L, T0));
            repository.save(passed("e2b", 21L, T0.plusSeconds(1)));
            repository.save(passed("e2a", 20L, T0.plusSeconds(1)));

            assertEquals(
                    List.of("e1", "e2a", "e2b", "e3"),
                    repository.executions(MODULE, TEST_CLASS).stream()
                            .map(TestExecution::executionId)
                            .toList());
        }
    }

    @Test
    void nonCompletedExecutionsAreStoredButExcludedFromAggregates() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(execution("e1", ExecutionState.SKIPPED, 0L, T0));
            repository.save(passed("e2", 100L, T0.plusSeconds(1)));

            assertEquals(2, repository.executions(MODULE, TEST_CLASS).size());

            TestHistory history = repository.history(MODULE, TEST_CLASS).orElseThrow();
            assertEquals(1, history.executionCount());
            assertEquals(0, history.failureCount());
            assertEquals(100.0, history.averageDurationMs());
        }
    }

    @Test
    void schemaIsVersionedAndReopeningIsIdempotent() throws Exception {
        Path database = tempDir.resolve("history.db");
        try (TestHistoryRepository repository = new TestHistoryRepository(database)) {
            assertEquals(TestHistoryRepository.CURRENT_SCHEMA_VERSION, repository.schemaVersion());
            repository.save(failed("e1", 100L, T0));
        }
        try (TestHistoryRepository repository = new TestHistoryRepository(database)) {
            assertEquals(TestHistoryRepository.CURRENT_SCHEMA_VERSION, repository.schemaVersion());
            assertEquals(1, repository.history(MODULE, TEST_CLASS).orElseThrow().executionCount());
        }
    }

    @Test
    void rejectsADatabaseWrittenByANewerSchema() throws Exception {
        Path database = tempDir.resolve("history.db");
        try (TestHistoryRepository repository = new TestHistoryRepository(database)) {
            assertEquals(1, repository.schemaVersion());
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA user_version = 99");
        }

        assertThrows(IllegalStateException.class, () -> new TestHistoryRepository(database));
    }

    @Test
    void rejectsANonPositiveRollingWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestHistoryRepository(tempDir.resolve("history.db"), 0));
    }

    @Test
    void historiesAreIsolatedPerTestIdentity() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(passed("e1", 100L, T0));
            repository.save(new TestExecution(
                    "e2", "commit-e2", "dspace-server-webapp", "org.dspace.app.rest.ItemIT",
                    TestType.INTEGRATION, ExecutionState.FAILED, 2000L, T0.plusSeconds(5)));

            assertFalse(repository.history("dspace-api", "org.dspace.app.rest.ItemIT").isPresent());
            assertTrue(repository.history("dspace-server-webapp", "org.dspace.app.rest.ItemIT").isPresent());
            assertEquals(1, repository.history(MODULE, TEST_CLASS).orElseThrow().executionCount());
        }
    }

    @Test
    void historyByIdentityDelegates() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(failed("e1", 100L, T0));

            assertEquals(
                    repository.history(MODULE, TEST_CLASS),
                    repository.history(new TestIdentity(MODULE, TEST_CLASS)));
        }
    }

    @Test
    void exposesTheRollingWindow() throws Exception {
        try (TestHistoryRepository defaults = new TestHistoryRepository(tempDir.resolve("default.db"))) {
            assertEquals(TestHistoryRepository.DEFAULT_ROLLING_WINDOW, defaults.rollingWindow());
        }
        try (TestHistoryRepository custom =
                new TestHistoryRepository(tempDir.resolve("custom.db"), 3)) {
            assertEquals(3, custom.rollingWindow());
        }
    }

    @Test
    void closeIsIdempotent() throws Exception {
        TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"));
        repository.close();
        repository.close();
    }

    @Test
    void onlySkippedExecutionsHaveNoHistory() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(execution("e1", ExecutionState.SKIPPED, 0L, T0));

            assertEquals(Optional.empty(), repository.history(MODULE, TEST_CLASS));
            assertEquals(1, repository.executions(MODULE, TEST_CLASS).size());
        }
    }

    @Test
    void latestStatusUsesDeterministicOrderForSameMillisecondExecutions() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(failed("a1", 100L, T0));
            repository.save(passed("b1", 200L, T0));

            TestHistory history = repository.history(MODULE, TEST_CLASS).orElseThrow();
            assertEquals(ExecutionState.DONE, history.lastStatus());
            assertEquals(T0, history.lastExecution());
            assertEquals(T0, history.lastFailure());
            assertEquals(0.5, RiskScorer.historicalRisk(history));
        }
    }

    @Test
    void corruptEnumValuesAreReportedWithContext() throws Exception {
        String database = tempDir.resolve("history.db").toAbsolutePath().toString();
        try (TestHistoryRepository repository = new TestHistoryRepository(Path.of(database))) {
            repository.save(passed("e1", 100L, T0));
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO test_execution "
                    + "(execution_id, commit_sha, module, test_class, test_type, status, duration_ms, executed_at) "
                    + "VALUES ('zz-corrupt', 'c', '" + MODULE + "', '" + TEST_CLASS
                    + "', 'UNIT', 'NOT_A_STATE', 10, " + T0.toEpochMilli() + ")");
        }

        try (TestHistoryRepository repository = new TestHistoryRepository(Path.of(database))) {
            IllegalStateException failure = assertThrows(
                    IllegalStateException.class,
                    () -> repository.executions(MODULE, TEST_CLASS));
            assertTrue(failure.getMessage().contains("zz-corrupt"));
            assertTrue(failure.getMessage().contains("NOT_A_STATE"));
        }
    }

    @Test
    void prunesToKeepTheMostRecentExecutionsPerTest() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            for (int i = 1; i <= 5; i++) {
                repository.save(passed("e" + i, i * 100L, T0.plusSeconds(i)));
            }
            repository.save(new TestExecution(
                    "other", "commit-other", "dspace-server-webapp", "OtherIT",
                    TestType.INTEGRATION, ExecutionState.DONE, 5L, T0));

            assertEquals(3, repository.pruneKeepingMostRecent(2));

            assertEquals(
                    List.of("e4", "e5"),
                    repository.executions(MODULE, TEST_CLASS).stream()
                            .map(TestExecution::executionId)
                            .toList());
            assertEquals(1, repository.executions("dspace-server-webapp", "OtherIT").size());
            assertEquals(0, repository.pruneKeepingMostRecent(2));
        }
    }

    @Test
    void prunesExecutionsOlderThanACutoff() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(passed("e1", 100L, T0));
            repository.save(passed("e2", 200L, T0.plusSeconds(10)));
            repository.save(passed("e3", 300L, T0.plusSeconds(20)));

            assertEquals(1, repository.pruneOlderThan(T0.plusSeconds(10)));

            assertEquals(
                    List.of("e2", "e3"),
                    repository.executions(MODULE, TEST_CLASS).stream()
                            .map(TestExecution::executionId)
                            .toList());
            assertEquals(0, repository.pruneOlderThan(T0.plusSeconds(10)));
        }
    }

    @Test
    void rejectsInvalidPruneArguments() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> repository.pruneKeepingMostRecent(0));
            assertThrows(NullPointerException.class, () -> repository.pruneOlderThan(null));
        }
    }

    @Test
    void servesTheHistorySourceContractByIdentity() throws Exception {
        try (TestHistoryRepository repository = new TestHistoryRepository(tempDir.resolve("history.db"))) {
            repository.save(passed("e1", 100L, T0));
            TestIdentity identity = new TestIdentity(MODULE, TEST_CLASS);

            assertEquals(repository.history(MODULE, TEST_CLASS), repository.history(identity));
            assertEquals(repository.executions(MODULE, TEST_CLASS), repository.executions(identity));

            TestHistorySource source = repository;
            assertEquals(repository.history(identity), source.history(identity));
            assertEquals(repository.executions(identity), source.executions(identity));
            assertEquals(Optional.empty(), source.history(new TestIdentity(MODULE, "unknown")));
            assertEquals(List.of(), source.executions(new TestIdentity(MODULE, "unknown")));
        }
    }

    @Test
    void historyIsOneConsistentSnapshotWhenAWriterCommitsMidRead() throws Exception {
        String database = tempDir.resolve("history.db").toAbsolutePath().toString();
        try (TestHistoryRepository repository = new TestHistoryRepository(Path.of(database))) {
            repository.save(passed("e1", 100L, T0));
        }

        try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + database);
                Connection writer = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            writer.setAutoCommit(false);
            try (PreparedStatement insert = writer.prepareStatement(
                    "INSERT INTO test_execution "
                            + "(execution_id, commit_sha, module, test_class, test_type, "
                            + "status, duration_ms, executed_at) "
                            + "VALUES ('e2', 'commit-e2', ?, ?, 'UNIT', 'FAILED', 200, ?)")) {
                insert.setString(1, MODULE);
                insert.setString(2, TEST_CLASS);
                insert.setLong(3, T0.plusSeconds(1).toEpochMilli());
                insert.executeUpdate();
            }

            // The writer commits right after the reader's first SQL statement is closed,
            // i.e. between the reads of a multi-statement history().
            Connection interleaving = connectionCommittingAfterFirstStatement(reader, () -> {
                try {
                    writer.commit();
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            });

            try (TestHistoryRepository repository = new TestHistoryRepository(
                    interleaving, TestHistoryRepository.DEFAULT_ROLLING_WINDOW)) {
                TestHistory history = repository.history(MODULE, TEST_CLASS).orElseThrow();

                // Either the whole pre-commit state or the whole post-commit state,
                // never a mixture that violates TestHistory invariants.
                assertEquals(
                        history.failureCount() > 0,
                        history.lastStatus() == ExecutionState.FAILED);
                if (history.executionCount() == 1) {
                    assertEquals(0, history.failureCount());
                    assertEquals(ExecutionState.DONE, history.lastStatus());
                    assertEquals(100.0, history.averageDurationMs());
                } else {
                    assertEquals(2, history.executionCount());
                    assertEquals(1, history.failureCount());
                    assertEquals(ExecutionState.FAILED, history.lastStatus());
                    assertEquals(150.0, history.averageDurationMs());
                }
            }
        }
    }

    private static Connection connectionCommittingAfterFirstStatement(
            Connection delegate, Runnable action) {
        AtomicBoolean fired = new AtomicBoolean();
        return (Connection) Proxy.newProxyInstance(
                TestHistoryRepositoryTest.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    Object result = invoke(delegate, method, args);
                    if (result instanceof PreparedStatement statement
                            && fired.compareAndSet(false, true)) {
                        return statementCommittingAfterFirstResultSet(statement, action);
                    }
                    return result;
                });
    }

    private static PreparedStatement statementCommittingAfterFirstResultSet(
            PreparedStatement delegate, Runnable action) {
        AtomicBoolean fired = new AtomicBoolean();
        return (PreparedStatement) Proxy.newProxyInstance(
                TestHistoryRepositoryTest.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    Object result = invoke(delegate, method, args);
                    if (result instanceof ResultSet resultSet
                            && fired.compareAndSet(false, true)) {
                        return resultSetCommittingOnClose(resultSet, action);
                    }
                    return result;
                });
    }

    private static ResultSet resultSetCommittingOnClose(ResultSet delegate, Runnable action) {
        return (ResultSet) Proxy.newProxyInstance(
                TestHistoryRepositoryTest.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        try {
                            return invoke(delegate, method, args);
                        } finally {
                            action.run();
                        }
                    }
                    return invoke(delegate, method, args);
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}

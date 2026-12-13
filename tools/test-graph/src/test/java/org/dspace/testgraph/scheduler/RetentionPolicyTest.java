package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the caller-owned retention policy on the history repository.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class RetentionPolicyTest {

    private static final String MODULE = "dspace-api";
    private static final String TEST_CLASS = "org.dspace.content.ItemServiceTest";
    private static final Instant T0 = Instant.parse("2026-01-10T09:00:00Z");

    @TempDir
    Path tempDir;

    private static TestExecution passed(String id, Instant executedAt) {
        return new TestExecution(
                id,
                "commit-" + id,
                MODULE,
                TEST_CLASS,
                TestType.UNIT,
                ExecutionState.DONE,
                100L,
                executedAt);
    }

    private static List<String> remaining(TestHistoryRepository repository) {
        return repository.executions(MODULE, TEST_CLASS).stream()
                .map(TestExecution::executionId)
                .toList();
    }

    @Test
    void appliesTheSizeBoundAndIsIdempotent() throws Exception {
        try (TestHistoryRepository repository =
                new TestHistoryRepository(tempDir.resolve("history.db"))) {
            for (int i = 1; i <= 4; i++) {
                repository.save(passed("e" + i, T0.plusSeconds(i)));
            }
            RetentionPolicy policy = new RetentionPolicy(2, Duration.ofDays(90));

            assertEquals(2, policy.applyTo(repository, T0.plusSeconds(4)));
            assertEquals(List.of("e3", "e4"), remaining(repository));
            assertEquals(0, policy.applyTo(repository, T0.plusSeconds(4)));
        }
    }

    @Test
    void appliesTheAgeBound() throws Exception {
        try (TestHistoryRepository repository =
                new TestHistoryRepository(tempDir.resolve("history.db"))) {
            for (int i = 1; i <= 4; i++) {
                repository.save(passed("e" + i, T0.plusSeconds(i)));
            }
            RetentionPolicy policy = new RetentionPolicy(10, Duration.ofSeconds(2));

            // cutoff = now - 2s = T0+2s: only e1 is strictly older.
            assertEquals(1, policy.applyTo(repository, T0.plusSeconds(4)));
            assertEquals(List.of("e2", "e3", "e4"), remaining(repository));
        }
    }

    @Test
    void rejectsInvalidPolicy() {
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(0, Duration.ofDays(1)));
        assertThrows(NullPointerException.class, () -> new RetentionPolicy(1, null));
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new RetentionPolicy(1, Duration.ofDays(-1)));
    }
}

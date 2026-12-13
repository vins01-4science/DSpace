package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class WaveExecutorTest {

    private static ExecutionCandidate candidate(String module, String testClass, TestType type) {
        return new ExecutionCandidate(module, testClass, type, ImpactReason.DIRECT_CHANGE, 10L);
    }

    private static ExecutionWave wave(ExecutionCandidate... candidates) {
        return new ExecutionWave(1, List.of(candidates));
    }

    private static Set<TestIdentity> identitiesOf(List<TestExecutionResult> results) {
        return results.stream().map(TestExecutionResult::identity).collect(Collectors.toSet());
    }

    private static TestExecutionResult resultOf(
            List<TestExecutionResult> results, String module) {
        return results.stream()
                .filter(result -> result.identity().module().equals(module))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void groupsUnitCandidatesOfOneModuleIntoASingleCommand() {
        FakeTestRunner runner = new FakeTestRunner();
        WaveExecutor executor = new WaveExecutor(new MavenRunnerAdapter(), runner);

        List<TestExecutionResult> results = executor.execute(wave(
                candidate("dspace-api", "org.dspace.b.BTest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, runner.tasks.size());
        assertEquals(
                List.of(
                        "mvn", "test", "-pl", "dspace-api",
                        "-DskipUnitTests=false",
                        "-Dtest=org.dspace.a.ATest,org.dspace.b.BTest",
                        "-Dsurefire.failIfNoSpecifiedTests=false"),
                runner.tasks.get(0).command());
        assertEquals(2, results.size());
        assertEquals(
                Set.of(
                        new TestIdentity("dspace-api", "org.dspace.a.ATest"),
                        new TestIdentity("dspace-api", "org.dspace.b.BTest")),
                identitiesOf(results));
    }

    @Test
    void keepsUnitAndIntegrationExecutionSeparateForTheSameModule() {
        FakeTestRunner runner = new FakeTestRunner();
        WaveExecutor executor = new WaveExecutor(runner);

        executor.execute(wave(
                candidate("dspace-api", "org.dspace.content.ItemServiceIT", TestType.INTEGRATION),
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT)));

        assertEquals(2, runner.tasks.size());
        assertEquals("test", runner.tasks.get(0).command().get(1));
        assertEquals("verify", runner.tasks.get(1).command().get(1));
        assertTrue(runner.tasks.get(0).command().contains(
                "-Dtest=org.dspace.content.ItemServiceTest"));
        assertTrue(runner.tasks.get(1).command().contains(
                "-Dit.test=org.dspace.content.ItemServiceIT"));
    }

    @Test
    void groupsPerModuleInDeterministicModuleOrder() {
        FakeTestRunner runner = new FakeTestRunner();
        WaveExecutor executor = new WaveExecutor(runner);

        executor.execute(wave(
                candidate("dspace-server-webapp", "org.dspace.app.rest.ItemIT", TestType.INTEGRATION),
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT)));

        assertEquals(2, runner.tasks.size());
        assertEquals("dspace-api", runner.tasks.get(0).command().get(3));
        assertEquals("dspace-server-webapp", runner.tasks.get(1).command().get(3));
    }

    @Test
    void duplicateIdentityInOneWaveExecutesOnceAndMergesMetadata() {
        FakeTestRunner runner = new FakeTestRunner();
        WaveExecutor executor = new WaveExecutor(runner);

        List<TestExecutionResult> results = executor.execute(wave(
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.content.ItemServiceTest", TestType.INTEGRATION)));

        assertEquals(1, runner.tasks.size());
        assertEquals(1, results.size());
        assertEquals("verify", runner.tasks.get(0).command().get(1),
                "integration is the broader execution and wins");
    }

    @Test
    void producesDeterministicCommandsAndResultsForPermutedInput() {
        FakeTestRunner forwardRunner = new FakeTestRunner();
        FakeTestRunner backwardRunner = new FakeTestRunner();
        ExecutionCandidate first = candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT);
        ExecutionCandidate second = candidate("dspace-api", "org.dspace.b.BTest", TestType.UNIT);
        ExecutionCandidate third = candidate("dspace-api", "org.dspace.c.CIT", TestType.INTEGRATION);

        List<TestExecutionResult> forward = new WaveExecutor(forwardRunner)
                .execute(wave(first, second, third));
        List<TestExecutionResult> backward = new WaveExecutor(backwardRunner)
                .execute(wave(third, second, first));

        assertEquals(
                forwardRunner.tasks.stream().map(TestExecutionTask::command).toList(),
                backwardRunner.tasks.stream().map(TestExecutionTask::command).toList());
        assertEquals(forward, backward);
    }

    @Test
    void emptyWaveExecutesNothing() {
        FakeTestRunner runner = new FakeTestRunner();

        List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave());

        assertTrue(results.isEmpty());
        assertTrue(runner.tasks.isEmpty());
    }

    @Test
    void runnerExceptionMarksEveryGroupMemberFailedWithTheMessage() {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> {
            throw new IllegalStateException("maven exploded");
        };

        List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.b.BTest", TestType.UNIT)));

        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(result -> result.state() == ExecutionState.FAILED));
        assertTrue(results.stream().allMatch(result -> result.exitCode() == TestExecutionResult.NO_EXIT_CODE));
        assertTrue(results.stream().allMatch(
                result -> result.failureMessage().contains("maven exploded")));
        assertEquals(
                Set.of(
                        new TestIdentity("dspace-api", "org.dspace.a.ATest"),
                        new TestIdentity("dspace-api", "org.dspace.b.BTest")),
                identitiesOf(results));
    }

    @Test
    void checkedRunnerExceptionIsAlsoConvertedToFailed() {
        WaveExecutor executor = new WaveExecutor(task -> {
            throw new IOException("maven binary missing");
        });

        List<TestExecutionResult> results = executor.execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, results.size());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
        assertTrue(results.get(0).failureMessage().contains("maven binary missing"));
    }

    @Test
    void nullRunnerVerdictIsFailedNotLost() {
        WaveExecutor executor = new WaveExecutor(task -> null);

        List<TestExecutionResult> results = executor.execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, results.size());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void errorFromRunnerIsConvertedToFailedAndOtherGroupsStillRun() {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> {
            if (task.identity().module().equals("dspace-api")) {
                throw new AssertionError("broken runner");
            }
            return List.of(TestExecutionResult.done(task.identity(), 1L));
        };

        List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT),
                candidate("dspace-server-webapp", "org.dspace.app.rest.ItemIT", TestType.INTEGRATION)));

        assertEquals(2, results.size());
        assertEquals(ExecutionState.FAILED, resultOf(results, "dspace-api").state());
        assertTrue(resultOf(results, "dspace-api").failureMessage().contains("broken runner"));
        assertEquals(ExecutionState.DONE, resultOf(results, "dspace-server-webapp").state());
    }

    @Test
    void interruptStopsDispatchingRemainingGroups() {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> {
            throw new InterruptedException("stopped");
        };

        try {
            List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                    candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT),
                    candidate("dspace-server-webapp", "org.dspace.app.rest.ItemIT", TestType.INTEGRATION)));

            assertEquals(1, runner.tasks.size(), "no group may run after an interrupt");
            assertEquals(1, results.size());
            assertEquals(ExecutionState.FAILED, results.get(0).state());
            assertTrue(Thread.currentThread().isInterrupted(),
                    "the interrupt flag must be restored");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void taskCarriesEverySelectedIdentityOfTheGroup() {
        FakeTestRunner runner = new FakeTestRunner();

        new WaveExecutor(runner).execute(wave(
                candidate("dspace-api", "org.dspace.b.BTest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, runner.tasks.size());
        assertEquals(
                Set.of(
                        new TestIdentity("dspace-api", "org.dspace.a.ATest"),
                        new TestIdentity("dspace-api", "org.dspace.b.BTest")),
                Set.copyOf(runner.tasks.get(0).identities()));
        assertEquals(TestType.UNIT, runner.tasks.get(0).testType());
    }

    @Test
    void keepsPerIdentityVerdictsOfOneGroup() {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> task.identities().stream()
                .map(identity -> identity.testClass().contains("BTest")
                        ? TestExecutionResult.failed(identity, 1, 0L, "b failed")
                        : TestExecutionResult.done(identity, 0L))
                .toList();

        List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.b.BTest", TestType.UNIT)));

        assertEquals(2, results.size());
        assertEquals(ExecutionState.DONE, results.stream()
                .filter(result -> result.identity().testClass().contains("ATest"))
                .findFirst()
                .orElseThrow()
                .state());
        assertEquals(ExecutionState.FAILED, results.stream()
                .filter(result -> result.identity().testClass().contains("BTest"))
                .findFirst()
                .orElseThrow()
                .state());
    }

    @Test
    void missingVerdictForAGroupMemberIsFailedNeverDone() {
        FakeTestRunner runner = new FakeTestRunner();
        runner.behavior = task -> List.of(
                TestExecutionResult.done(task.identity(), 0L));

        List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT),
                candidate("dspace-api", "org.dspace.b.BTest", TestType.UNIT)));

        assertEquals(2, results.size());
        TestExecutionResult missing = results.stream()
                .filter(result -> result.identity().testClass().contains("BTest"))
                .findFirst()
                .orElseThrow();
        assertEquals(ExecutionState.FAILED, missing.state());
        assertTrue(missing.failureMessage().contains("no verdict"));
    }

    @Test
    void verdictForAForeignIdentityIsIgnored() {
        FakeTestRunner runner = new FakeTestRunner();
        TestIdentity foreign = new TestIdentity("dspace-api", "org.dspace.zzz.ForeignTest");
        runner.behavior = task -> List.of(TestExecutionResult.done(foreign, 0L));

        List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

        assertEquals(1, results.size());
        assertEquals(new TestIdentity("dspace-api", "org.dspace.a.ATest"),
                results.get(0).identity());
        assertEquals(ExecutionState.FAILED, results.get(0).state());
    }

    @Test
    void duplicateVerdictsKeepTheHighestPrecedenceSoAFailureIsNeverLost() {
        TestIdentity identity = new TestIdentity("dspace-api", "org.dspace.a.ATest");
        TestExecutionResult done = TestExecutionResult.done(identity, 0L);
        TestExecutionResult failed =
                TestExecutionResult.failed(identity, 1, 0L, "late failure");

        for (List<TestExecutionResult> verdicts
                : List.of(List.of(done, failed), List.of(failed, done))) {
            FakeTestRunner runner = new FakeTestRunner();
            runner.behavior = task -> verdicts;

            List<TestExecutionResult> results = new WaveExecutor(runner).execute(wave(
                    candidate("dspace-api", "org.dspace.a.ATest", TestType.UNIT)));

            assertEquals(1, results.size(), verdicts.toString());
            assertEquals(ExecutionState.FAILED, results.get(0).state(), verdicts.toString());
            assertEquals("late failure", results.get(0).failureMessage(), verdicts.toString());
        }
    }

    @Test
    void rejectsNullWave() {
        WaveExecutor executor = new WaveExecutor(new FakeTestRunner());

        assertThrows(NullPointerException.class, () -> executor.execute(null));
    }
}

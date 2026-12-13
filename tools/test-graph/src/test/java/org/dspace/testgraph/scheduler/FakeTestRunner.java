package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Recording {@link TestRunner} for scheduler tests. It never starts Maven: it
 * records every task and delegates the verdicts to a configurable behavior.
 */
final class FakeTestRunner implements TestRunner {

    @FunctionalInterface
    interface Behavior {
        List<TestExecutionResult> apply(TestExecutionTask task) throws Exception;
    }

    final List<TestExecutionTask> tasks = new ArrayList<>();
    Behavior behavior = task -> task.identities().stream()
            .map(identity -> TestExecutionResult.done(identity, 0L))
            .toList();
    Consumer<TestExecutionTask> onRun = task -> { };

    @Override
    public List<TestExecutionResult> run(TestExecutionTask task) throws Exception {
        tasks.add(task);
        onRun.accept(task);
        return behavior.apply(task);
    }

    List<String> executedTestClasses() {
        return tasks.stream()
                .flatMap(task -> task.identities().stream())
                .map(TestIdentity::testClass)
                .toList();
    }

    long executionsOf(String testClass) {
        return tasks.stream()
                .filter(task -> task.identities().stream()
                        .anyMatch(identity -> identity.testClass().equals(testClass)))
                .count();
    }
}

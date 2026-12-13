package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Recording {@link TestRunner} for scheduler tests. It never starts Maven: it
 * records every task and delegates the verdict to a configurable behavior.
 */
final class FakeTestRunner implements TestRunner {

    @FunctionalInterface
    interface Behavior {
        TestExecutionResult apply(TestExecutionTask task) throws Exception;
    }

    final List<TestExecutionTask> tasks = new ArrayList<>();
    Behavior behavior = task -> TestExecutionResult.done(task.identity(), 0L);
    Consumer<TestExecutionTask> onRun = task -> { };

    @Override
    public TestExecutionResult run(TestExecutionTask task) throws Exception {
        tasks.add(task);
        onRun.accept(task);
        return behavior.apply(task);
    }

    List<String> executedTestClasses() {
        return tasks.stream().map(task -> task.identity().testClass()).toList();
    }

    long executionsOf(String testClass) {
        return tasks.stream()
                .filter(task -> task.identity().testClass().equals(testClass))
                .count();
    }
}

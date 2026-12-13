package org.dspace.testgraph.scheduler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * One unit of parallel work: a module, a test type and the candidates that
 * belong to both.
 *
 * <p>The group is the granularity at which {@link WorkerPool} schedules work:
 * all candidates of a group share the same Maven invocation surface (one
 * module {@code target/} directory, one Surefire or Failsafe configuration), so
 * they must run together and never split across two workers. Every candidate
 * must match the group's module and test type, identities are unique inside a
 * group, and the candidate list is immutable.</p>
 *
 * <p>{@link #groupAll(List)} turns a flat selection into groups: it deduplicates
 * by {@link TestIdentity} (merging metadata conservatively, exactly like
 * {@link CandidateMerger}), then orders groups by {@code (module, test type)}
 * and candidates by {@link ExecutionCandidate#DETERMINISTIC_ORDER}. The output
 * is therefore identical for any permutation of the input.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record ModuleExecutionGroup(
        String module,
        TestType testType,
        List<ExecutionCandidate> candidates) {

    public ModuleExecutionGroup {
        Objects.requireNonNull(module, "module must not be null");
        Objects.requireNonNull(testType, "testType must not be null");
        Objects.requireNonNull(candidates, "candidates must not be null");
        if (module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("a group must contain at least one candidate");
        }
        Set<TestIdentity> identities = new HashSet<>();
        for (ExecutionCandidate candidate : candidates) {
            Objects.requireNonNull(candidate, "candidates must not contain null elements");
            if (!candidate.module().equals(module)) {
                throw new IllegalArgumentException(
                        "candidate " + candidate.identity() + " belongs to another module");
            }
            if (candidate.testType() != testType) {
                throw new IllegalArgumentException(
                        "candidate " + candidate.identity() + " belongs to another test type");
            }
            if (!identities.add(candidate.identity())) {
                throw new IllegalArgumentException(
                        "duplicate candidate in group: " + candidate.identity());
            }
        }
        candidates = List.copyOf(candidates);
    }

    /** Identities of the group in candidate order. */
    public List<TestIdentity> identities() {
        return candidates.stream().map(ExecutionCandidate::identity).toList();
    }

    /**
     * Groups a flat selection deterministically: deduplicate by identity,
     * then split by {@code (module, test type)}.
     */
    public static List<ModuleExecutionGroup> groupAll(List<ExecutionCandidate> candidates) {
        Objects.requireNonNull(candidates, "candidates must not be null");

        Map<TestIdentity, ExecutionCandidate> deduplicated =
                new TreeMap<>(TestIdentity.DETERMINISTIC_ORDER);
        for (ExecutionCandidate candidate : candidates) {
            Objects.requireNonNull(candidate, "candidates must not contain null elements");
            deduplicated.merge(candidate.identity(), candidate, ExecutionCandidate::mergeMetadata);
        }

        Map<GroupKey, List<ExecutionCandidate>> groups = new TreeMap<>();
        for (ExecutionCandidate candidate : deduplicated.values()) {
            groups.computeIfAbsent(
                            new GroupKey(candidate.module(), candidate.testType()),
                            ignored -> new ArrayList<>())
                    .add(candidate);
        }

        List<ModuleExecutionGroup> result = new ArrayList<>(groups.size());
        for (Map.Entry<GroupKey, List<ExecutionCandidate>> entry : groups.entrySet()) {
            List<ExecutionCandidate> ordered = entry.getValue().stream()
                    .sorted(ExecutionCandidate.DETERMINISTIC_ORDER)
                    .toList();
            result.add(new ModuleExecutionGroup(
                    entry.getKey().module(), entry.getKey().testType(), ordered));
        }
        return List.copyOf(result);
    }

    private record GroupKey(String module, TestType testType) implements Comparable<GroupKey> {

        @Override
        public int compareTo(GroupKey other) {
            int byModule = module.compareTo(other.module);
            return byModule != 0 ? byModule : testType.compareTo(other.testType);
        }
    }
}

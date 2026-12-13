package org.dspace.testgraph.scheduler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a validated {@link ExecutionPlan} from TestGraph selection output.
 *
 * <p>Selections can be added as {@code (module, FQCN)} pairs or as the
 * comma-separated {@code ut.csv}/{@code it.csv} content for one module. Phase 1
 * produces a single {@link WaveType#SINGLE_PASS} wave, sorted deterministically.
 * Duplicate identities are merged conservatively (see
 * {@link ExecutionCandidate#mergeMetadata(ExecutionCandidate)}): integration
 * wins over unit, the most severe impact reason wins, and so on.</p>
 *
 * <p>{@link #build()} runs {@link PlanValidator}, so a malformed
 * {@code indexVersion} or a missing commit is rejected here.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ExecutionPlanBuilder {

    private final Map<TestIdentity, ExecutionCandidate> selections = new LinkedHashMap<>();
    private String commit;
    private String baseSha;
    private String indexVersion;
    private ExecutionStrategy strategy = ExecutionStrategy.SINGLE_PASS;
    private Confidence confidence = Confidence.HIGH;
    private FallbackReason fallbackReason = FallbackReason.NONE;

    public ExecutionPlanBuilder commit(String commit) {
        this.commit = commit;
        return this;
    }

    public ExecutionPlanBuilder baseSha(String baseSha) {
        this.baseSha = baseSha;
        return this;
    }

    public ExecutionPlanBuilder indexVersion(String indexVersion) {
        this.indexVersion = indexVersion;
        return this;
    }

    public ExecutionPlanBuilder strategy(ExecutionStrategy strategy) {
        this.strategy = strategy;
        return this;
    }

    public ExecutionPlanBuilder confidence(Confidence confidence) {
        this.confidence = confidence;
        return this;
    }

    public ExecutionPlanBuilder fallbackReason(FallbackReason fallbackReason) {
        this.fallbackReason = fallbackReason;
        return this;
    }

    /**
     * Adds one {@code (module, FQCN)} selection with the default direct-change reason.
     */
    public ExecutionPlanBuilder add(TestType testType, String module, String testClass) {
        return add(testType, module, testClass, ImpactReason.DIRECT_CHANGE);
    }

    /**
     * Adds one {@code (module, FQCN)} selection.
     */
    public ExecutionPlanBuilder add(
            TestType testType, String module, String testClass, ImpactReason impactReason) {
        ExecutionCandidate candidate = new ExecutionCandidate(
                module, testClass, testType, impactReason, null, null, Confidence.HIGH, null);
        selections.merge(
                candidate.identity(),
                candidate,
                (current, incoming) -> current.mergeMetadata(incoming));
        return this;
    }

    /**
     * Adds a comma-separated selection (the shape of {@code ut.csv}/{@code it.csv})
     * for a single module. Blank tokens are ignored.
     */
    public ExecutionPlanBuilder addCsv(TestType testType, String module, String csv) {
        if (csv == null) {
            throw new IllegalArgumentException("csv must not be null");
        }
        for (String token : csv.split(",")) {
            String testClass = token.trim();
            if (!testClass.isEmpty()) {
                add(testType, module, testClass);
            }
        }
        return this;
    }

    /**
     * Builds and validates the plan.
     *
     * @throws IllegalArgumentException when the plan is invalid
     */
    public ExecutionPlan build() {
        if (commit == null) {
            throw new IllegalArgumentException("commit must not be null");
        }
        if (indexVersion == null) {
            throw new IllegalArgumentException("indexVersion must not be null");
        }

        List<ExecutionCandidate> candidates = selections.values().stream()
                .sorted(ExecutionCandidate.DETERMINISTIC_ORDER)
                .toList();
        List<ExecutionWave> waves = candidates.isEmpty()
                ? List.of()
                : List.of(new ExecutionWave(1, WaveType.SINGLE_PASS, candidates));

        ExecutionPlan plan = ExecutionPlan.of(
                ExecutionPlan.SCHEMA_VERSION,
                commit,
                baseSha,
                indexVersion,
                strategy,
                confidence,
                fallbackReason,
                waves);
        new PlanValidator().validate(plan);
        return plan;
    }
}

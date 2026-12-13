# M5 Validation Protocol (pre-registered)

Status: **pre-registered** - this document is committed before any M5 measurement.
Changes after the first measurement are allowed only as a new versioned commit
with a written rationale, and they invalidate the measurements taken under the
previous version.

Scope: validate the selective scheduler against full-suite execution before
selective execution can become the sole PR gate (SPEC §11, PLAN §8).

## 1. Question and decision rule

Question: with the selective plan as the prediction and the full suite as the
ground truth, what is the recall of the selector, and can we prove a 99% lower
bound at 95% confidence?

The selector may become the sole PR gate only when **all** of the following hold:

1. `0` unexplained false negatives (every false negative has a recorded root cause).
2. `0` missed-dependency false negatives (selection defects).
3. The Clopper-Pearson 95% lower bound on recall is `>= 0.99`.

Otherwise, full-suite execution remains the gate and the published bound is the
result (`docs/VALIDATION-PROTOCOL.md` §9).

## 2. Ground truth

The ground truth is the **full-suite run** (`mvn test` for UT and IT of every
module) executed at the same commit as the selective run. A test that fails in
the full run is a real failure for that replay, with one exception:

**Flaky exclusion.** A failure that passes on rerun is flaky and is excluded
from recall. Every failure is rerun up to two times; the first pass classifies
the failure as `FLAKY`. Reruns are recorded, not discarded, and the report keeps
the flaky count next to the bound.

A test that the selective run *passed* while the full run *failed* is recorded
as `unreproducedFailure`, not as a false negative: it is not a selection defect,
but it is a flakiness signal that the report must surface.

## 3. Corpus

### 3.1 Population and window

- Window: a fixed 12-month window recorded in the corpus manifest (currently
  `2025-12-01T00:00:00Z` to `2026-11-30T23:59:59Z`). The window is closed: both
  endpoints are inclusive, and it never moves once registration starts.
- Eligible: merged PRs in the window whose merge commit is reachable from the
  validated branch and whose diff touches at least one Java file.
- Excluded before sampling: PRs that change global configuration (they always
  fall back by design and measure nothing), PRs with an unbuildable merge
  commit, and PRs already present in the manifest.

### 3.2 Sampling rule

Deterministic systematic sample over the eligible PRs sorted by
`(mergedAt, pr)`:

1. `k = ceil(population / target)`.
2. Take PRs at ranks `1, 1 + k, 1 + 2k, ...`.
3. Drop a sampled PR only for the exclusions above; never replace it by choice.

The rule is deterministic and auditable from the manifest: anyone can rebuild
the same list from the same window and population. The manifest lists the
chosen entries explicitly, so replay does not depend on the sampling code.

### 3.3 Manifest schema

`CorpusManifest` (JSON, schema version `1.0`):

```json
{
  "schemaVersion": "1.0",
  "entries": [
    {
      "commit": "0123456789abcdef0123456789abcdef01234567",
      "pr": 1234,
      "mergedAt": "2026-03-14T10:12:00Z"
    }
  ],
  "samplingRule": "systematic every k-th merged PR sorted by (mergedAt, pr), k = ceil(population / target)",
  "window": {
    "from": "2025-12-01T00:00:00Z",
    "to": "2026-11-30T23:59:59Z"
  },
  "minimumCorpusSize": 300,
  "notes": "M5 replay corpus, registered 2026-12-13"
}
```

Validation: the window is non-empty and ordered, commits are unique, timestamps
are ISO-8601 instants, `minimumCorpusSize >= 1`.

### 3.4 Minimum corpus size

- The manifest floor is **300 replayed PRs** (`minimumCorpusSize: 300`).
- The statistical sample size is **failure events**, not commits: `n = TP + FN`.
  Most PRs are green, so the bound is computed on the failures the corpus
  actually produces.
- The rule of three (`1 - 3/n`) reaches 99% at `n = 300`, but it is an
  approximation: the exact Clopper-Pearson bound at 300 zero-miss events is
  0.9878. **368 zero-miss failure events** are needed for the exact 99% bound
  (`1 - 0.025^(1/n) >= 0.99`). The report states both numbers.
- Seeded fault injection (a mutation in a changed production class, replayed
  through the same selective plan) is allowed to create failure events, and is
  recorded per entry. It never replaces a real replay: seeded events are
  reported as a separate stratum.

## 4. Procedure

1. Check out the merge commit of each manifest entry in a clean worktree.
2. Build once; generate the selective execution plan.
3. Job A: run the selective plan. Job B: run the full suite. Jobs are separate
   CI jobs so each stays inside the 360-minute limit.
4. Rerun every failure up to twice; record outcomes.
5. Classify every difference with the taxonomy in §5.
6. Aggregate with `ShadowComparison` and `MetricsCollector`; compute the recall
   bound with `RecallStatistics`.
7. Publish the JSON report (§7) as a CI artifact and append the outcome to the
   findings register.

## 5. Root-cause taxonomy

| Category            | Meaning                                                        | Counts as defect |
| ------------------- | -------------------------------------------------------------- | ---------------- |
| `FLAKY`             | Failed in the full run, passed on rerun                         | No               |
| `INFRASTRUCTURE`    | Environment, network, database or timeout; not reproducible    | No               |
| `MISSED_DEPENDENCY` | A real graph edge is missing: the test should have been selected | **Yes**        |
| `UNEXPLAINED`       | No cause recorded yet                                          | **Yes (blocker)** |

Precedence: rerun pass, then recorded cause, then unexplained. A failed rerun
does not explain anything by itself. Every `INFRASTRUCTURE` classification
needs a written justification in the report.

## 6. Metrics and formulas

Per replay and aggregate (`MetricsReport`):

```text
selectionPercentage = 100 * selectedTests / totalTests      (gated efficiency metric)
mappingCoverage     = selectedTests / totalTests            (0..1)
precision           = TP / (TP + FP)                        (reported, never gated)
recall              = TP / (TP + FN)                        (primary quality metric)
regressionEscapeRate = FN / (TP + FN)                       (1 - recall)
fallbackRate        = 1 when the plan fell back, else 0
averageTestDuration = executionDuration / executedTests
firstFeedbackDuration = duration of the first completed result
```

`TP` = selected test that failed in the full suite, `FP` = selected test that
passed, `FN` = unselected or skipped test that failed. Precision is reported but
not gated: most PRs have no failures, so its denominator is small and noisy.

## 7. Report

The JSON report is the `MetricsReport` plus a validation block:

```json
{
  "corpusManifest": "sha256 of the manifest file",
  "replays": 300,
  "failureEvents": 368,
  "recallPointEstimate": 0.9973,
  "recallLowerBound95": 0.9901,
  "ruleOfThreeApproximation": 0.9918,
  "flakyExcluded": 4,
  "falseNegatives": {"flaky": 4, "infrastructure": 1, "missedDependency": 0, "unexplained": 0},
  "zeroUnexplainedFalseNegatives": true,
  "publication": "bound met"
}
```

## 8. Shadow-mode cost budget

- Sample rate: 10% of eligible PRs, deterministic systematic sample (§3.2).
- Two jobs per shadow run (selective and full), on separate runners.
- Hard job timeout: **360 minutes** each (GitHub Actions limit). A job that
  hits the timeout is an `INFRASTRUCTURE` failure of the shadow run, not of the
  selector.
- Budget cap: 20 shadow runs per month, i.e. at most 40 jobs. Runs over the cap
  are queued for the next month; the sample is never widened to catch up.
- Shadow mode never blocks a PR: its result is an artifact, not a gate.

## 9. Publication rule

Always publish the numbers, never only the verdict:

- If the lower bound is `>= 0.99` with zero unexplained and zero
  missed-dependency false negatives, report `bound met` and the selector is
  eligible to become the sole gate.
- Otherwise report `bound not met` **with the achieved bound and its sample
  size**, and keep the full suite as the gate. A weak bound is a result, not a
  failure to hide.
- The bound is always published with the corpus manifest hash and the number of
  failure events, so the claim can be recomputed from the artifacts.

## 10. Known limitations

- The replay corpus is historical: the impact index used at replay time may be
  newer than the replayed commit, which can only make the selector look better.
  The report records the index version per replay.
- Seeded faults are synthetic and weigh the corpus towards failures that the
  graph is likely to catch; they are reported as a separate stratum and never
  merged into the real-replay bound.
- The full suite itself can be flaky; the rerun rule reduces but does not
  eliminate this noise, which is why flaky counts are published next to the
  bound.

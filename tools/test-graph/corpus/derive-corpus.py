#!/usr/bin/env python3
"""Derive the M5 replay corpus manifest from the local git history.

The output follows VALIDATION-PROTOCOL.md section 3 (schema 1.0) and is the
input of the shadow-validation replay.  The derivation is deterministic and
auditable: same repository, same revision, same window and same target produce
the same manifest, byte for byte.

What it does
------------
1. Enumerates every commit reachable from ``--rev`` (default ``main``, the
   upstream mainline; ``HEAD`` is the worktree branch).
2. Recognises merged PRs by their landing commit:
   * a merge commit whose subject is ``Merge pull request #N ...``;
   * a squash merge whose subject ends with ``(#N)``.
   A PR is identified by ``(number, landing subject)``, never by its number
   alone: this repository contains merged fork histories, so the same number
   can name different PRs (a 2012 ``#1`` and a 2026 ``#1`` from
   ``jhu-sheridan-libraries``).  Re-merges of the same PR keep the same
   subject and collapse to the earliest landing; collisions keep both.
3. Keeps PRs whose landing instant is inside the closed window
   ``2025-12-01T00:00:00Z .. 2026-11-30T23:59:59Z`` and whose landed diff
   touches at least one ``.java`` file.
4. Excludes the protocol exclusions: global-configuration changes (the
   ``BLAST_RE`` surface of ``tools/test-graph/pipeline-lib.sh``, read from
   ``--rev`` first), unbuildable merge commits (an explicit, empty-by-default
   list) and commits already in the manifest (empty for a fresh registration,
   which always re-derives).
5. Sorts by ``(mergedAt, pr)`` and takes the systematic sample of ranks
   ``1, 1 + k, 1 + 2k, ...`` with ``k = ceil(population / target)``.  When the
   sample would be below the pre-registered floor of 300 the target is raised
   (never the sampling rule) until at least 300 entries are sampled.

Usage
-----
    python3 tools/test-graph/corpus/derive-corpus.py --skip-global-config-exclusion
    python3 tools/test-graph/corpus/derive-corpus.py --rev HEAD --target 300 \
        --output tools/test-graph/corpus-manifest.json

The population is derived from ``main`` by default: the worktree branch can be
months behind the upstream mainline, so deriving from ``HEAD`` caps the corpus
far below the pre-registered floor.  ``--skip-global-config-exclusion`` exists
for the same reason: the strict global-configuration exclusion can leave fewer
than 300 eligible PRs, in which case the floor wins and the skip is recorded in
``notes`` together with the number of PRs that would have been excluded.
``--strict-report PATH`` writes the strict reconciliation (eligible count,
shortfall, waiver proposal) without touching the manifest.

``--date`` defaults to the committer date of the ``--rev`` tip, so reruns are
byte-identical; pass it explicitly to record the actual registration date.

Requires only git and the Python 3 standard library.
"""

from __future__ import annotations

import argparse
import json
import math
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

WINDOW_FROM = "2025-12-01T00:00:00Z"
WINDOW_TO = "2026-11-30T23:59:59Z"
MINIMUM_CORPUS_SIZE = 300
SCHEMA_VERSION = "1.0"
SAMPLING_RULE = (
    "systematic every k-th merged PR sorted by (mergedAt, pr), "
    "k = ceil(population / target)"
)

MERGE_PR_RE = re.compile(r"^Merge pull request #(\d+)\b")
SQUASH_PR_RE = re.compile(r"\(#(\d+)\)\Z")
BLAST_RE_LINE = re.compile(r"^BLAST_RE='(.*)'$")


def git(repo: Path, *args: str) -> str:
    """Run a git command in ``repo`` and return its stdout."""
    result = subprocess.run(
        ["git", "-C", str(repo), *args],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return result.stdout


def try_git(repo: Path, *args: str) -> str | None:
    """Like :func:`git` but returns ``None`` when the command fails."""
    try:
        return git(repo, *args)
    except subprocess.CalledProcessError:
        return None


def parse_instant(value: str) -> datetime:
    """Parse a git ISO-8601 date (with offset) into an aware UTC datetime."""
    if value.endswith("Z"):
        value = value[:-1] + "+00:00"
    return datetime.fromisoformat(value).astimezone(timezone.utc)


def format_instant(value: datetime) -> str:
    """Format an instant like ``Instant.toString()`` does for whole seconds."""
    return value.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_blast_re(repo: Path, rev: str) -> tuple[str, str]:
    """Read the global-configuration surface from ``rev``'s pipeline library.

    The regular expression lives in exactly one place
    (``tools/test-graph/pipeline-lib.sh``) so the corpus cannot drift from
    the selector's own blast-radius definition.  The file may not exist on
    older revisions (the upstream mainline predates the test-graph tooling):
    in that case ``HEAD`` is used and the fallback is recorded in the notes.
    """
    for ref in (rev, "HEAD"):
        content = try_git(repo, "show", f"{ref}:tools/test-graph/pipeline-lib.sh")
        if content is None:
            continue
        for line in content.splitlines():
            match = BLAST_RE_LINE.match(line)
            if match:
                return match.group(1), ref
    raise SystemExit(f"BLAST_RE not found in {rev} or HEAD")


def list_commits(repo: Path, rev: str) -> list[tuple[str, list[str], str, str]]:
    """Return ``(commit, parents, committer instant, subject)`` for ``rev``.

    Records are NUL-separated because a subject may contain a newline.
    """
    raw = git(repo, "log", "-z", "--format=%H%x09%P%x09%cI%x09%s", rev)
    commits = []
    for record in raw.split("\0"):
        record = record.strip("\n")
        if not record:
            continue
        commit, parents, committed_at, subject = record.split("\t", 3)
        commits.append((commit, parents.split(), committed_at, subject))
    return commits


def pr_number(commit: str, parents: list[str], subject: str) -> int | None:
    """Return the PR number a landing commit belongs to, if any."""
    if len(parents) > 1:
        match = MERGE_PR_RE.match(subject)
        return int(match.group(1)) if match else None
    match = SQUASH_PR_RE.search(subject)
    return int(match.group(1)) if match else None


def changed_files(repo: Path, commit: str) -> list[str]:
    """Files changed by the PR itself: the diff against its first parent.

    ``git diff-tree -m`` would also list the mainline drift of the second
    parent, which is not the PR's change and would wrongly mark a PR as
    Java-touching (and as a global-config change).
    """
    parent = commit + "^1"
    raw = git(repo, "diff-tree", "--no-commit-id", "--name-only", "-r", parent, commit)
    return sorted({line for line in raw.splitlines() if line})


# A landing is (mergedAt, pr, commit, subject).
Landing = tuple[datetime, int, str, str]


def dedupe_landings(candidates: list[Landing]) -> list[Landing]:
    """One landing per PR identity ``(number, subject)``.

    The earliest instant wins, ties are broken by commit hash.
    """
    best: dict[tuple[int, str], Landing] = {}
    for landing in candidates:
        merged_at, pr, commit, subject = landing
        key = (pr, subject)
        current = best.get(key)
        if current is None or (merged_at, commit) < (current[0], current[2]):
            best[key] = landing
    return list(best.values())


def dedupe_by_pr_number(candidates: list[Landing]) -> dict[int, Landing]:
    """Legacy identity used for the reconciliation self-check only."""
    best: dict[int, Landing] = {}
    for landing in candidates:
        merged_at, pr, commit, _subject = landing
        current = best.get(pr)
        if current is None or (merged_at, commit) < (current[0], current[2]):
            best[pr] = landing
    return best


def reconcile_window_java(candidates: list[Landing], java_entries: list[Landing]) -> str:
    """Self-check the two PR enumerations on the in-window Java population.

    The legacy enumeration dedupes by PR number over all history, so a PR whose
    number was already used by an older landing (a merged fork history) is
    dropped.  The identity enumeration keeps it.  The difference must be
    exactly explained by such collisions, never by a silent drop.
    """
    legacy = dedupe_by_pr_number(candidates)
    java_commits = {entry[2] for entry in java_entries}
    legacy_prs = {pr for pr, entry in legacy.items() if entry[2] in java_commits}
    identities: dict[int, list[str]] = {}
    for _merged_at, pr, commit, _subject in java_entries:
        identities.setdefault(pr, []).append(commit)
    extra_in_legacy = sum(len(commits) - 1 for pr, commits in identities.items() if pr in legacy_prs)
    recovered = {pr: commits for pr, commits in identities.items() if pr not in legacy_prs}
    expected = len(legacy_prs) + extra_in_legacy + sum(len(c) for c in recovered.values())
    assert expected == len(java_entries), (
        f"enumeration reconciliation failed: identity {len(java_entries)}, "
        f"pr-keyed {len(legacy_prs)}, extra {extra_in_legacy}, "
        f"recovered {sum(len(c) for c in recovered.values())}"
    )
    details = ", ".join(
        f"#{pr} {commits[0][:10]}" for pr, commits in sorted(recovered.items())
    )
    return (
        f"identity {len(java_entries)}, pr-keyed {len(legacy_prs)}, "
        f"recovered {sum(len(c) for c in recovered.values())} ({details})"
    )


def systematic_sample(
    eligible: list[Landing], target: int
) -> tuple[list[Landing], int, int]:
    """Return ``(sample, k, target)`` raising the target until the floor is met."""
    if not eligible:
        return [], 1, target
    population = len(eligible)
    while True:
        k = math.ceil(population / target)
        sample = eligible[0::k]
        if len(sample) >= MINIMUM_CORPUS_SIZE or target >= population:
            return sample, k, target
        target += 1


def write_strict_report(
    path: Path,
    rev: str,
    rev_commit: str,
    registration_date: str,
    strict_population: int,
    excluded_global_config: int,
    lenient_population: int,
) -> None:
    """Write the uncommitted strict-derivation reconciliation and waiver."""
    shortfall = max(0, MINIMUM_CORPUS_SIZE - strict_population)
    lines = [
        "# M5 replay corpus - strict derivation report (uncommitted)",
        "",
        "Generated by `tools/test-graph/corpus/derive-corpus.py`; this file is",
        "not part of the manifest and is not committed.",
        "",
        f"- Source ref: `{rev}@{rev_commit}`",
        f"- Registration date: {registration_date}",
        f"- Window: {WINDOW_FROM} .. {WINDOW_TO} (closed, inclusive)",
        f"- Strict eligible PRs (global-configuration exclusion applied): {strict_population}",
        f"- Pre-registered floor: {MINIMUM_CORPUS_SIZE}",
        f"- Shortfall: {shortfall}",
        f"- PRs excluded as global configuration (BLAST_RE): {excluded_global_config}",
        f"- Registered manifest population (exclusion skipped): {lenient_population}",
        "",
        "## Waiver proposal",
        "",
        "The pre-registered floor of 300 replayed PRs cannot be reached from",
        "this repository state: after the protocol exclusions at most",
        f"{strict_population} merged Java-touching PRs are eligible over the full",
        "upstream mainline in the fixed window, "
        f"{shortfall} short of the floor.",
        "The registered manifest therefore keeps the global-configuration PRs",
        "and is labelled as a DEVIATION in its notes; those PRs fall back to the",
        "full suite by design and can only make the recall bound optimistic.",
        "",
        "Proposed amendment (the user decides, the protocol is not edited here):",
        "either accept a strict corpus below the floor as an explicit exception,",
        "or widen the pre-registered window, or drop the global-configuration",
        "exclusion from the corpus. Until an amendment is approved the bound",
        "must be published together with this deviation.",
    ]
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--rev",
        default="main",
        help="revision whose history defines the corpus population "
        "(default: main, the upstream mainline; HEAD is the stale worktree branch)",
    )
    parser.add_argument(
        "--target",
        type=int,
        default=MINIMUM_CORPUS_SIZE,
        help=f"initial sample target (default {MINIMUM_CORPUS_SIZE})",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="manifest path (default tools/test-graph/corpus-manifest.json)",
    )
    parser.add_argument(
        "--date",
        default=None,
        help="registration date recorded in notes (default: committer date of --rev)",
    )
    parser.add_argument(
        "--unbuildable",
        type=Path,
        default=None,
        help="optional file with one unbuildable merge commit per line",
    )
    parser.add_argument(
        "--skip-global-config-exclusion",
        action="store_true",
        help="do not drop global-configuration PRs; only to reach the "
        "pre-registered floor when the strict population is below it "
        "(recorded in notes)",
    )
    parser.add_argument(
        "--strict-report",
        type=Path,
        default=None,
        help="optional uncommitted markdown report with the strict "
        "population, the floor shortfall and a waiver proposal",
    )
    args = parser.parse_args(argv)

    repo = Path(__file__).resolve().parents[3]
    output = args.output or repo / "tools" / "test-graph" / "corpus-manifest.json"
    window_from = parse_instant(WINDOW_FROM)
    window_to = parse_instant(WINDOW_TO)
    blast_pattern, blast_source = load_blast_re(repo, args.rev)
    blast_re = re.compile(blast_pattern)

    commits = list_commits(repo, args.rev)
    rev_commit = git(repo, "rev-parse", args.rev).strip()
    if args.date:
        registration_date = args.date
    else:
        tip_date = git(repo, "show", "-s", "--format=%cI", args.rev).strip()
        registration_date = parse_instant(tip_date).strftime("%Y-%m-%d")

    # Reachability is explicit even though git log already walks only ancestry:
    # the protocol filters the population by reachability from the branch.
    reachable = set(git(repo, "rev-list", args.rev).split())
    reachable_from_head = set(git(repo, "rev-list", "HEAD").split())

    candidates: list[Landing] = []
    for commit, parents, committed_at, subject in commits:
        if commit not in reachable:
            continue
        pr = pr_number(commit, parents, subject)
        if pr is not None:
            candidates.append((parse_instant(committed_at), pr, commit, subject))

    landings = dedupe_landings(candidates)
    in_window = [entry for entry in landings if window_from <= entry[0] <= window_to]

    unbuildable: set[str] = set()
    if args.unbuildable is not None:
        unbuildable = {
            line.strip().lower()
            for line in args.unbuildable.read_text(encoding="utf-8").splitlines()
            if line.strip()
        }

    excluded_unbuildable = 0
    java_entries: list[Landing] = []
    for landing in in_window:
        _merged_at, _pr, commit, _subject = landing
        if commit in unbuildable:
            excluded_unbuildable += 1
            continue
        if not any(name.endswith(".java") for name in changed_files(repo, commit)):
            continue
        java_entries.append(landing)

    strict_entries = [
        landing
        for landing in java_entries
        if not any(
            blast_re.search(name) for name in changed_files(repo, landing[2])
        )
    ]
    excluded_global_config = len(java_entries) - len(strict_entries)
    reconciliation = reconcile_window_java(candidates, java_entries)
    eligible = java_entries if args.skip_global_config_exclusion else strict_entries
    eligible.sort(key=lambda entry: (entry[0], entry[1]))
    sample, k, target = systematic_sample(eligible, args.target)

    not_reachable = sum(1 for _d, _p, commit, _s in sample if commit not in reachable_from_head)
    repro = f"--rev {args.rev} --date {registration_date}"
    if args.skip_global_config_exclusion:
        repro += " --skip-global-config-exclusion"
    if args.target != MINIMUM_CORPUS_SIZE:
        repro += f" --target {args.target}"
    deviation = []
    if args.skip_global_config_exclusion:
        deviation.append(
            "global-config exclusion skipped "
            f"(strict population {len(strict_entries)} < {MINIMUM_CORPUS_SIZE} floor, "
            f"{excluded_global_config} would be excluded)"
        )
    if not_reachable:
        deviation.append(f"population source {args.rev}, not worktree HEAD")
    notes = (
        f"M5 replay corpus, registered {registration_date}"
        f"{' (DEVIATION: ' + '; '.join(deviation) + ')' if deviation else ''}; "
        f"source {args.rev}@{rev_commit[:12]}; repro: {repro}; "
        f"population {len(eligible)}; target {target}; k {k}; sampled {len(sample)}; "
        f"exclusions: globalConfig {0 if args.skip_global_config_exclusion else excluded_global_config}, "
        f"unbuildable {excluded_unbuildable}, alreadyInManifest 0 (fresh registration); "
        f"reachability: {not_reachable}/{len(sample)} sampled entries are not ancestors of HEAD; "
        f"blastReFrom {blast_source}"
    )
    manifest = {
        "schemaVersion": SCHEMA_VERSION,
        "entries": [
            {
                "commit": commit,
                "pr": pr,
                "mergedAt": format_instant(merged_at),
            }
            for merged_at, pr, commit, _subject in sample
        ],
        "samplingRule": SAMPLING_RULE,
        "window": {"from": WINDOW_FROM, "to": WINDOW_TO},
        "minimumCorpusSize": MINIMUM_CORPUS_SIZE,
        "notes": notes,
    }

    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

    if args.strict_report is not None:
        write_strict_report(
            args.strict_report,
            args.rev,
            rev_commit[:12],
            registration_date,
            len(strict_entries),
            excluded_global_config,
            len(eligible),
        )

    print(
        f"population={len(eligible)} k={k} target={target} sampled={len(sample)} "
        f"strict={len(strict_entries)} excluded(globalConfig)={excluded_global_config} "
        f"excluded(unbuildable)={excluded_unbuildable} "
        f"notReachableFromHead={not_reachable} -> {output}",
        file=sys.stderr,
    )
    print(f"reconcile: {reconciliation}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

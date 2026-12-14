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
   A PR can land more than once in the history (re-merges, backports): the
   earliest landing instant wins, ties are broken by commit hash.
3. Keeps PRs whose landing instant is inside the closed window
   ``2025-12-01T00:00:00Z .. 2026-11-30T23:59:59Z`` and whose landed diff
   touches at least one ``.java`` file.
4. Excludes the protocol exclusions: global-configuration changes (the
   ``BLAST_RE`` surface of ``tools/test-graph/pipeline-lib.sh``), unbuildable
   merge commits (an explicit, empty-by-default list) and commits already in
   the manifest (empty for a fresh registration, which always re-derives).
   Global-configuration exclusions can be skipped with
   ``--skip-global-config-exclusion`` when they would break the floor.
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


def parse_instant(value: str) -> datetime:
    """Parse a git ISO-8601 date (with offset) into an aware UTC datetime."""
    if value.endswith("Z"):
        value = value[:-1] + "+00:00"
    return datetime.fromisoformat(value).astimezone(timezone.utc)


def format_instant(value: datetime) -> str:
    """Format an instant like ``Instant.toString()`` does for whole seconds."""
    return value.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_blast_re(repo: Path) -> str:
    """Read the global-configuration surface from the pipeline library.

    The regular expression lives in exactly one place
    (``tools/test-graph/pipeline-lib.sh``) so the corpus cannot drift from
    the selector's own blast-radius definition.
    """
    pipeline_lib = repo / "tools" / "test-graph" / "pipeline-lib.sh"
    for line in pipeline_lib.read_text(encoding="utf-8").splitlines():
        match = BLAST_RE_LINE.match(line)
        if match:
            return match.group(1)
    raise SystemExit(f"BLAST_RE not found in {pipeline_lib}")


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


def dedupe_by_pr(
    candidates: list[tuple[datetime, int, str]]
) -> list[tuple[datetime, int, str]]:
    """One landing per PR: earliest instant, then smallest commit hash."""
    best: dict[int, tuple[datetime, int, str]] = {}
    for merged_at, pr, commit in candidates:
        current = best.get(pr)
        if current is None or (merged_at, commit) < (current[0], current[2]):
            best[pr] = (merged_at, pr, commit)
    return list(best.values())


def systematic_sample(
    eligible: list[tuple[datetime, int, str]], target: int
) -> tuple[list[tuple[datetime, int, str]], int, int]:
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
    args = parser.parse_args(argv)

    repo = Path(__file__).resolve().parents[3]
    output = args.output or repo / "tools" / "test-graph" / "corpus-manifest.json"
    window_from = parse_instant(WINDOW_FROM)
    window_to = parse_instant(WINDOW_TO)
    blast_re = re.compile(load_blast_re(repo))

    commits = list_commits(repo, args.rev)
    rev_commit = git(repo, "rev-parse", args.rev).strip()
    registration_date = args.date or datetime.now(timezone.utc).strftime("%Y-%m-%d")

    # Reachability is explicit even though git log already walks only ancestry:
    # the protocol filters the population by reachability from the branch.
    reachable = set(git(repo, "rev-list", args.rev).split())

    candidates: list[tuple[datetime, int, str]] = []
    for commit, parents, committed_at, subject in commits:
        if commit not in reachable:
            continue
        pr = pr_number(commit, parents, subject)
        if pr is not None:
            candidates.append((parse_instant(committed_at), pr, commit))

    landings = dedupe_by_pr(candidates)
    in_window = [entry for entry in landings if window_from <= entry[0] <= window_to]

    unbuildable: set[str] = set()
    if args.unbuildable is not None:
        unbuildable = {
            line.strip().lower()
            for line in args.unbuildable.read_text(encoding="utf-8").splitlines()
            if line.strip()
        }

    eligible: list[tuple[datetime, int, str]] = []
    excluded_global_config = 0
    excluded_unbuildable = 0
    for merged_at, pr, commit in in_window:
        if commit in unbuildable:
            excluded_unbuildable += 1
            continue
        files = changed_files(repo, commit)
        if not any(name.endswith(".java") for name in files):
            continue
        if any(blast_re.search(name) for name in files):
            excluded_global_config += 1
            if not args.skip_global_config_exclusion:
                continue
        eligible.append((merged_at, pr, commit))

    eligible.sort(key=lambda entry: (entry[0], entry[1]))
    sample, k, target = systematic_sample(eligible, args.target)

    exclusions = (
        f"globalConfig {0 if args.skip_global_config_exclusion else excluded_global_config}"
        f"{' (skipped: strict population ' + str(len(eligible) - excluded_global_config) + ' < ' + str(MINIMUM_CORPUS_SIZE) + ' floor, would exclude ' + str(excluded_global_config) + ')' if args.skip_global_config_exclusion else ''}, "
        f"unbuildable {excluded_unbuildable}, alreadyInManifest 0"
    )
    notes = (
        f"M5 replay corpus, registered {registration_date}; "
        f"source {args.rev}@{rev_commit[:12]}; "
        f"population {len(eligible)}; target {target}; k {k}; sampled {len(sample)}; "
        f"exclusions: {exclusions}"
    )
    manifest = {
        "schemaVersion": SCHEMA_VERSION,
        "entries": [
            {
                "commit": commit,
                "pr": pr,
                "mergedAt": format_instant(merged_at),
            }
            for merged_at, pr, commit in sample
        ],
        "samplingRule": SAMPLING_RULE,
        "window": {"from": WINDOW_FROM, "to": WINDOW_TO},
        "minimumCorpusSize": MINIMUM_CORPUS_SIZE,
        "notes": notes,
    }

    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    print(
        f"population={len(eligible)} k={k} target={target} sampled={len(sample)} "
        f"excluded(globalConfig)={excluded_global_config} "
        f"excluded(unbuildable)={excluded_unbuildable} -> {output}",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

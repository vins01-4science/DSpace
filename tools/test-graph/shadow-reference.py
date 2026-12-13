#!/usr/bin/env python3
"""Convert Surefire/Failsafe XML into the ExecuteCommand results schema.

This is the ground-truth recorder of the shadow validation workflow
(tools/test-graph/docs/VALIDATION-PROTOCOL.md §2). It emits one row per test
class and, next to the rows, a status document that says whether the full
reference is complete:

* every reactor module is mapped to its module directory and its Maven
  outcome is recorded;
* a module with test sources must have produced at least one report;
* no reactor module may be SKIPPED (an upstream failure truncated the run);
* no report may be unparseable (a truncated XML is truncated evidence);
* the Maven exit code must be known (a killed job has none).

A truncated reference can only overstate recall: an unbuilt module has no
failures to miss. The workflow therefore refuses to publish a bound unless
``complete`` is true.

Module directories are the same names the execution plan uses (``dspace-api``);
reports written at the repository root belong to the root module and are
recorded as ``.``.

Usage:
  shadow-reference.py --root DIR --out results.json --status status.json \
      [--maven-log build.log] [--maven-exit CODE]

@author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
"""

import argparse
import glob
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

RANK = {"DONE": 0, "SKIPPED": 1, "FAILED": 2}
REACTOR_LINE = re.compile(
    r"^\[INFO\] (?P<name>.+?) \.{2,} (?P<outcome>SUCCESS|FAILURE|SKIPPED) "
    r"\[\s*[0-9.]+ s\]\s*$"
)
BUILD_LINE = re.compile(r"^\[(?:INFO|ERROR)\] BUILD (SUCCESS|FAILURE)")


def module_of(relative_path):
    """Module directory of a report path, ``.`` for the repository root."""
    path = relative_path.replace(os.sep, "/")
    while path.startswith("./"):
        path = path[2:]
    if path.startswith("target/"):
        return "."
    marker = "/target/"
    if marker in path:
        return path.split(marker, 1)[0]
    return os.path.dirname(path) or "."


def local_name(tag):
    return tag.rsplit("}", 1)[-1]


def child_text(element, name):
    for child in element:
        if local_name(child.tag) == name and child.text and child.text.strip():
            return child.text.strip()
    return None


def pom_names(root):
    """Map Maven display name and artifactId to module directories."""
    names = {}
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in (".git", "target", "node_modules"))
        if "pom.xml" not in filenames:
            continue
        relative = os.path.relpath(dirpath, root).replace(os.sep, "/")
        try:
            project = ET.parse(os.path.join(dirpath, "pom.xml")).getroot()
        except (ET.ParseError, OSError):
            continue
        if local_name(project.tag) != "project":
            continue
        for key in (child_text(project, "name"), child_text(project, "artifactId")):
            if key:
                names.setdefault(key, relative)
    return names


def parse_reactor(log_path):
    """Reactor modules and the build result from a Maven log."""
    modules = []
    build_result = None
    if not log_path or not os.path.isfile(log_path):
        return modules, build_result
    in_summary = False
    with open(log_path, encoding="utf-8", errors="replace") as log:
        for line in log:
            line = line.rstrip("\n")
            if "Reactor Summary" in line:
                in_summary = True
                continue
            build = BUILD_LINE.match(line)
            if build:
                build_result = build.group(1)
                continue
            if not in_summary:
                continue
            match = REACTOR_LINE.match(line)
            if match:
                modules.append((match.group("name").strip(), match.group("outcome")))
    return modules, build_result


def has_test_sources(root, module):
    base = root if module == "." else os.path.join(root, module)
    return any(
        os.path.isdir(os.path.join(base, "src", kind))
        for kind in ("test/java", "test/resources", "test")
    )


def convert(root):
    states, messages, durations = {}, {}, {}
    unparseable = []
    paths = sorted(
        glob.glob(os.path.join(root, "**", "target", "surefire-reports", "TEST-*.xml"),
                  recursive=True)
        + glob.glob(os.path.join(root, "**", "target", "failsafe-reports", "TEST-*.xml"),
                   recursive=True)
    )
    for path in paths:
        relative = os.path.relpath(path, root)
        module = module_of(relative)
        try:
            suite = ET.parse(path).getroot()
        except ET.ParseError:
            unparseable.append(relative.replace(os.sep, "/"))
            continue
        for case in suite.iter("testcase"):
            cls = case.get("classname") or suite.get("name")
            if not cls:
                continue
            key = (module, cls)
            failure = case.find("failure")
            error = case.find("error")
            skipped = case.find("skipped") is not None
            state = "FAILED" if failure is not None or error is not None else (
                "SKIPPED" if skipped else "DONE")
            # Default to DONE so a class whose tests all passed is emitted too.
            if RANK[state] > RANK[states.get(key, "DONE")]:
                states[key] = state
            else:
                states.setdefault(key, state)
            if failure is not None or error is not None:
                node = failure if failure is not None else error
                text = (node.get("message") or node.text or "failed").strip()
                messages[key] = text.splitlines()[0][:300] or "failed"
            try:
                durations[key] = durations.get(key, 0) + int(float(case.get("time") or 0) * 1000)
            except ValueError:
                pass
    rows = [
        {
            "module": module,
            "testClass": cls,
            "state": states[(module, cls)],
            "exitCode": 1 if states[(module, cls)] == "FAILED" else 0,
            "durationMs": durations.get((module, cls), 0),
            "failureMessage": messages.get((module, cls))
            if states[(module, cls)] == "FAILED" else None,
        }
        for module, cls in sorted(states)
    ]
    return rows, unparseable


def status_document(root, rows, unparseable, maven_log, maven_exit):
    modules_with_reports = sorted({row["module"] for row in rows})
    reactor, build_result = parse_reactor(maven_log)
    names = pom_names(root)
    reactor_modules, unmapped, skipped = [], [], []
    for name, outcome in reactor:
        module = names.get(name)
        if module is None:
            unmapped.append(name)
            continue
        reactor_modules.append({"name": name, "module": module, "outcome": outcome})
        if outcome == "SKIPPED":
            skipped.append(module)
    reported = set(modules_with_reports)
    missing = sorted(
        {entry["module"] for entry in reactor_modules}
        - reported
        - {module for module in skipped}
    )
    missing = [module for module in missing if has_test_sources(root, module)]
    complete = (
        bool(reactor_modules)
        and build_result is not None
        and maven_exit is not None
        and not unmapped
        and not skipped
        and not missing
        and not unparseable
    )
    return {
        "mavenExitCode": maven_exit,
        "buildResult": build_result,
        "reactorModules": reactor_modules,
        "modulesWithReports": modules_with_reports,
        "skippedModules": sorted(set(skipped)),
        "missingModules": missing,
        "unmappedModules": sorted(set(unmapped)),
        "unparseableReports": sorted(unparseable),
        "complete": complete,
    }


def write_json(path, value):
    directory = os.path.dirname(os.path.abspath(path))
    os.makedirs(directory, exist_ok=True)
    with open(path, "w", encoding="utf-8") as out:
        json.dump(value, out, indent=2)
        out.write("\n")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=".", help="repository root to scan")
    parser.add_argument("--out", required=True, help="results JSON output")
    parser.add_argument("--status", required=True, help="reference status JSON output")
    parser.add_argument("--maven-log", help="Maven build log with the reactor summary")
    parser.add_argument("--maven-exit", type=int, help="Maven exit code of the reference run")
    args = parser.parse_args(argv)

    root = os.path.abspath(args.root)
    rows, unparseable = convert(root)
    status = status_document(
        root, rows, unparseable, args.maven_log, args.maven_exit)
    write_json(args.out, rows)
    write_json(args.status, status)
    print("{} result rows, {} reactor modules, complete={}".format(
        len(rows), len(status["reactorModules"]), str(status["complete"]).lower()))
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Runs the checks of the harness and sums up their reports; see README.md."""

import argparse
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]

# The modules that hold checks: it sees every codec, desktop is kept off its class path, and capture's checks reach
# into its internal packages
MODULES = ["it", "desktop", "capture"]

RESULTS = ROOT / "target" / "harness" / "results.jsonl"

VERDICTS = ["pass", "fail", "difference", "skip", "error"]


def report_files():
    return sorted(path for module in MODULES for path in (ROOT / module / "target" / "harness").glob("*.jsonl"))


def surefire_files():
    return [path for module in MODULES for path in (ROOT / module / "target" / "surefire-reports").glob("TEST-*.xml")]


def run(arguments):
    for path in report_files() + surefire_files():
        path.unlink()
    maven = shutil.which("mvn")
    if maven is None:
        sys.exit("mvn is not on PATH")
    command = [maven, "-Pharness", "-pl", ",".join(MODULES), "-am", "test",
               # a module after one with failures runs too; the reports decide the exit code
               "-Dmaven.test.failure.ignore=true",
               "-Dgroups=harness" + ("-" + arguments.check if arguments.check else "")]
    if arguments.offline:
        command.insert(1, "-o")
    # through the environment: the shell that runs mvn on Windows would take a | of the expression for a pipe
    environment = dict(os.environ, SMALT_HARNESS_SHARD=arguments.shard or "", SMALT_HARNESS_CASE=arguments.case or "")
    command += arguments.maven
    print(" ".join(command), flush=True)
    died = []
    with subprocess.Popen(command, cwd=ROOT, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          encoding="utf-8", errors="replace") as maven:
        for line in maven.stdout:
            print(line, end="", flush=True)
            # ignoring test failures, Maven goes on after a test JVM that crashed or never started, too
            if "forked VM terminated" in line or "error in the forked process" in line:
                died.append("a test JVM died")
    if maven.returncode:
        died.append(f"the build failed ({maven.returncode})")
    # a module whose tests carry the tag has to report; a shard or an expression may leave it no case
    if not (arguments.shard or arguments.case):
        tag = '"harness-' + (arguments.check + '"' if arguments.check else "")
        reporting = {path.parents[2].name for path in report_files()}
        died += [f"{module} ran no case" for module in MODULES if module not in reporting
                 and any(tag in path.read_text(encoding="utf-8") for path in
                         (ROOT / module / "src" / "test" / "java").rglob("*.java"))]
    return died


def report():
    """Merges the reports of the modules and prints what did not pass; returns the exit code."""
    rows = []
    planned = []
    for path in report_files():
        with open(path, encoding="utf-8") as lines:
            for line in map(json.loads, lines):
                if "planned" in line:
                    planned += [(line["check"], case, path.parents[2].name) for case in line["planned"]]
                else:
                    rows.append(line)
    done = {(row["check"], row["input"]) for row in rows}
    rows += [{"check": check, "input": case, "format": case.split(":", 1)[1].rsplit("/", 1)[0], "module": module,
              "verdict": "error", "details": {"rules": 0, "broken": [], "judges": [], "measures": {},
                                              "error": "the case never ended: its JVM died"}}
             for check, case, module in planned if (check, case) not in done]
    rows.sort(key=lambda row: (row["check"], row["input"]))
    if not rows:
        print("no case ran: nothing was checked")
        return 1
    RESULTS.parent.mkdir(parents=True, exist_ok=True)
    with open(RESULTS, "w", encoding="utf-8", newline="\n") as out:
        out.writelines(json.dumps(row) + "\n" for row in rows)
    unapproved = {}
    limits = sorted({name.removesuffix(".approved") for row in rows for name, value in
                     row["details"]["measures"].items() if name.endswith(".approved") and not value})
    for row in rows:
        # what a check found and leaves to the owner to judge, whatever the verdict
        for name, value in row["details"]["measures"].items():
            if name.startswith("report.") and value:
                print(f"{'REPORT':10} {row['check']}  {row['input']}  {name[7:]}")
                entries = [f"{key}: {answer}" for key, answer in value.items()] if isinstance(value, dict) else value
                for entry in entries if isinstance(entries, list) else [entries]:
                    print(f"             {entry}")
        if row["verdict"] == "pass":
            continue
        print(f"{row['verdict'].upper():10} {row['check']}  {row['input']}")
        if "error" in row["details"]:
            print("             " + row["details"]["error"].splitlines()[0])
        for broken in row["details"]["broken"]:
            known = f" [{broken['difference']}]" if "difference" in broken else ""
            print(f"             {broken['rule']}: {broken['message']}{known}")
            if known and broken.get("ceiling", 0) is None:
                print(f"             {broken['difference']} has no ceiling")
            if known and not broken["approved"]:
                unapproved[broken["difference"]] = unapproved.get(broken["difference"], 0) + 1
    counts = {verdict: sum(row["verdict"] == verdict for row in rows) for verdict in VERDICTS}
    print(", ".join(f"{count} {verdict}" for verdict, count in counts.items()) + f"; {RESULTS}")
    if unapproved:
        print("differences the owner has not approved: "
              + ", ".join(f"{name} ({count})" for name, count in sorted(unapproved.items())))
    if limits:
        print("limits the owner has not approved, so provisional ones are in force: " + ", ".join(limits))
    # a failure outside a case, such as a test that could not list its cases
    failed = 0
    for path in surefire_files():
        suite = re.search(r"<testsuite [^>]*>", path.read_text(encoding="utf-8", errors="replace")).group()
        failed += sum(int(count) for count in re.findall(r' (?:errors|failures)="(\d+)"', suite))
    if failed > counts["fail"] + counts["error"]:
        print(f"{failed - counts['fail'] - counts['error']} tests failed outside the cases: see the surefire reports")
        return 1
    if counts["skip"] == len(rows):
        print("every case was skipped: nothing was checked")
        return 1
    return 1 if counts["fail"] or counts["error"] else 0


def main():
    # a console of another encoding must not end the run
    sys.stdout.reconfigure(errors="replace")
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    runner = commands.add_parser("run", help="run the checks, then report")
    runner.add_argument("--check", help="one check, for example cost; all of them by default")
    runner.add_argument("--shard", help="<k>/<n>: one of n parts, k from 1")
    runner.add_argument("--case", help="a regular expression: the cases whose id it is found in")
    runner.add_argument("--offline", action="store_true", help="run Maven offline")
    runner.add_argument("maven", nargs="*", help="further Maven arguments, after --")
    commands.add_parser("report", help="sum up the reports of the last run")
    arguments = parser.parse_args()
    if arguments.command == "run":
        died = run(arguments)
        verdict = report()
        for problem in sorted(set(died)):
            print("the run is not complete: " + problem)
        sys.exit(1 if verdict or died else 0)
    sys.exit(report())


if __name__ == "__main__":
    main()

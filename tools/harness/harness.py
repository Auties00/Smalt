#!/usr/bin/env python3
"""Runs the checks of the harness and sums up their reports; see README.md."""

import argparse
import json
import pathlib
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]

# The modules that hold checks: it sees every codec, desktop is kept off its class path
MODULES = ["it", "desktop"]

RESULTS = ROOT / "target" / "harness" / "results.jsonl"

VERDICTS = ["pass", "fail", "difference", "skip", "error"]


def report_files():
    return sorted(path for module in MODULES for path in (ROOT / module / "target" / "harness").glob("*.jsonl"))


def run(arguments):
    for path in report_files():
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
    if arguments.shard:
        command.append("-Dsmalt.harness.shard=" + arguments.shard)
    if arguments.case:
        command.append("-Dsmalt.harness.case=" + arguments.case)
    command += arguments.maven
    print(" ".join(command), flush=True)
    status = subprocess.run(command, cwd=ROOT).returncode
    if status:
        sys.exit(f"the build failed ({status}): no verdict")


def report():
    """Merges the reports of the modules and prints what did not pass; returns the exit code."""
    rows = []
    for path in report_files():
        with open(path, encoding="utf-8") as lines:
            rows += [json.loads(line) for line in lines]
    rows.sort(key=lambda row: (row["check"], row["input"]))
    if not rows:
        print("no case ran: nothing was checked")
        return 1
    RESULTS.parent.mkdir(parents=True, exist_ok=True)
    with open(RESULTS, "w", encoding="utf-8", newline="\n") as out:
        out.writelines(json.dumps(row) + "\n" for row in rows)
    unapproved = {}
    for row in rows:
        if row["verdict"] == "pass":
            continue
        print(f"{row['verdict'].upper():10} {row['check']}  {row['input']}")
        if "error" in row["details"]:
            print("             " + row["details"]["error"].splitlines()[0])
        for broken in row["details"]["broken"]:
            known = f" [{broken['difference']}]" if "difference" in broken else ""
            print(f"             {broken['rule']}: {broken['message']}{known}")
            if known and not broken["approved"]:
                unapproved[broken["difference"]] = unapproved.get(broken["difference"], 0) + 1
    counts = {verdict: sum(row["verdict"] == verdict for row in rows) for verdict in VERDICTS}
    print(", ".join(f"{count} {verdict}" for verdict, count in counts.items()) + f"; {RESULTS}")
    if unapproved:
        print("differences the owner has not approved: "
              + ", ".join(f"{name} ({count})" for name, count in sorted(unapproved.items())))
    return 1 if counts["fail"] or counts["error"] else 0


def main():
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
        run(arguments)
    sys.exit(report())


if __name__ == "__main__":
    main()

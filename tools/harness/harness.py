#!/usr/bin/env python3
"""Runs the checks of the harness and sums up their reports; see README.md."""

import argparse
import collections
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import time

from counts import Counts, environment as counted_environment

ROOT = pathlib.Path(__file__).resolve().parents[2]

# The modules that hold checks: it sees every codec, desktop is kept off its class path, and the checks of capture
# and aot reach into their internal packages
MODULES = ["it", "desktop", "capture", "aot"]

RESULTS = ROOT / "target" / "harness" / "results.jsonl"

NEVER_ENDED = "the case never ended"

# a report that is older was left behind by another run
MAX_AGE_HOURS = 24

VERDICTS = ["pass", "fail", "difference", "skip", "error"]

# The failures of bugs that have a number: they fail all the same, and are only told from the new ones
KNOWN = pathlib.Path(__file__).resolve().parent / "known.tsv"

# What each case broke in some of its tries only, in its last run and in the one before
HISTORY = ROOT / "target" / "harness" / "unsteady.json"

# Noise that breaks one try in twenty breaks two tries of one case in every third run of 171 cases, so beyond that a
# second try no longer tells noise from a bug
UNSTEADY_SHARE = 0.05


def test_classes(check):
    """The classes with the tag of a check, by module."""
    classes = {}
    for module in MODULES:
        for path in sorted((ROOT / module / "src" / "test" / "java").rglob("*.java")):
            if f'@Tag("harness-{check}")' in path.read_text(encoding="utf-8"):
                classes.setdefault(module, []).append(path.stem)
    return classes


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
    modules = MODULES
    chosen = []
    if arguments.check and not any(argument.startswith("-Dtest=") for argument in arguments.maven):
        classes = test_classes(arguments.check)
        if not classes:
            sys.exit(f"no test has the tag harness-{arguments.check}")
        # named, so that the modules below do not load all their tests to find that none has the tag
        modules = list(classes)
        chosen = ["-Dtest=" + ",".join(name for names in classes.values() for name in names),
                  "-Dsurefire.failIfNoSpecifiedTests=false"]
    command = [maven, "-Pharness", "-pl", ",".join(modules), "-am", "test", *chosen,
               # a module after one with failures runs too; the reports decide the exit code
               "-Dmaven.test.failure.ignore=true",
               "-Dgroups=harness" + ("-" + arguments.check if arguments.check else "")]
    if arguments.offline:
        command.insert(1, "-o")
    # through the environment: the shell that runs mvn on Windows would take a | of the expression for a pipe
    environment = dict(counted_environment(arguments.may_miss), SMALT_HARNESS_SHARD=arguments.shard or "", SMALT_HARNESS_CASE=arguments.case or "")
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


def count(planned, rows):
    """Counts what became of the planned cases."""
    counts = Counts(planned)
    for row in rows:
        details = row["details"]
        if details.get("error", "").startswith(NEVER_ENDED):
            continue
        if row["verdict"] == "skip":
            reason = re.search(r"\[([a-z-]+:[^]]*)]", details.get("error", ""))
            counts.skip(row["input"], reason.group(1) if reason else "no reason")
        elif row["verdict"] == "pass" and not details.get("looked"):
            # Check skips such a case itself: one that says that it passed all the same did not run
            counts.skip(row["input"], "input:not-judged")
        elif row["verdict"] == "error" and not details.get("rules"):
            counts.rejected.append(f"{row['input']}: nothing could be judged")
        else:
            counts.run += 1
    return counts


def result(row):
    return row["verdict"], sorted((broken["rule"], broken["message"]) for broken in row["details"]["broken"])


class Known:
    """One line of known.tsv: the exact symptom of a bug with a number, in a rule of some cases of a check."""

    def __init__(self, line):
        self.bug, self.check, rule, case, message, most, self.example, self.beside, self.note = line.split("\t")
        self.rule, self.case, self.message = re.compile(rule), re.compile(case), re.compile(message, re.S)
        self.most = float(most) if most else None
        if self.most is not None and not {"ours", "theirs"} <= self.message.groupindex.keys():
            raise ValueError(f"{self.bug}: a most needs the groups ours and theirs")

    def explains(self, check, case, rule, message):
        found = self.message.fullmatch(message)
        return bool(found and check == self.check and self.rule.fullmatch(rule) and self.case.fullmatch(case)
                    and (self.most is None or abs(float(found["ours"]) - float(found["theirs"])) <= self.most))


def known(file=None):
    lines = (file or KNOWN).read_text(encoding="utf-8").splitlines()
    return [Known(line) for line in lines if line and not line.startswith("#")]


def judged(row):
    return row["verdict"] != "skip" and row["details"].get("rules")


def unchanged(rows, control):
    """Returns the cases of a run with a planted bug that say what they say without it, and those the control says
    nothing about, which prove nothing either way."""
    with open(control, encoding="utf-8") as lines:
        before = {(row["check"], row["input"]): row for row in map(json.loads, lines) if "planned" not in row}
    silent = [row["input"] for row in rows if not judged(before.get((row["check"], row["input"]),
                                                                    {"verdict": "skip", "details": {}}))]
    return [row["input"] for row in rows if row["input"] not in silent
            and result(before[row["check"], row["input"]]) == result(row)], silent


def unsteady(rows, fresh, complete):
    """Prints the rules that only some tries of a case broke; returns how many cases have one, and whether they fail.
    The share counts the last run of every case of the check, so that shards give what one run gives."""
    history = json.loads(HISTORY.read_text(encoding="utf-8")) if HISTORY.is_file() else {}
    judged = [row for row in rows if row["verdict"] not in ("skip", "error")]
    if complete:
        # cases that no longer exist
        ran = {row["check"] + " " + row["input"] for row in rows}
        checks = {row["check"] for row in rows}
        history = {key: entry for key, entry in history.items() if key in ran or key.split(" ")[0] not in checks}
    marked = 0
    failed = False
    for row in judged:
        key = row["check"] + " " + row["input"]
        rules = row["details"]["measures"].get("unsteady", {})
        entry = history.get(key, {"last": [], "before": []})
        if fresh:
            entry = {"last": sorted(rules), "before": entry["last"]}
        history[key] = entry
        marked += bool(rules)
        for rule, tries in rules.items():
            twice = rule in entry["before"]
            failed = failed or twice
            print(f"{'UNSTEADY':10} {row['check']}  {row['input']}  {rule}"
                  + (": FAILS, in two runs in a row" if twice else ""))
            for name in ("broken", "held", "reference"):
                print(f"             {name}: {' '.join(tries[name].split())[:300]}")
    HISTORY.parent.mkdir(parents=True, exist_ok=True)
    HISTORY.write_text(json.dumps(history, sort_keys=True), encoding="utf-8")
    for check in sorted({row["check"] for row in judged}):
        cases = [entry for key, entry in history.items() if key.split(" ")[0] == check]
        count = sum(bool(entry["last"]) for entry in cases)
        # one case alone is no share
        if count > 1 and count > UNSTEADY_SHARE * len(cases):
            failed = True
            print(f"{check}: FAILS, {count} of {len(cases)} cases are unsteady, more than {UNSTEADY_SHARE:.0%}")
    return marked, failed


def report(files=None, control=None, may_miss=(), old=False, fresh=False, complete=False):
    """Merges the reports of the modules, or some files, and prints what did not pass; returns the exit code. A fresh run
    enters the history of the unsteady cases, a complete one renews it; one with a planted bug leaves it alone."""
    rows = []
    planned = []
    empty = []
    for path in map(pathlib.Path, files) if files else report_files():
        hours = (time.time() - path.stat().st_mtime) / 3600
        if hours > MAX_AGE_HOURS and not old:
            empty.append(f"{path} is {hours / 24:.0f} days old (--old accepts it)")
        announced = False
        with open(path, encoding="utf-8") as lines:
            for number, line in enumerate(lines, 1):
                try:
                    line = json.loads(line)
                except ValueError:
                    # the JVM was stopped in the middle of it, or the file was not copied whole; it may be the plan
                    empty.append(f"{path}: line {number} is cut off")
                    continue
                if "planned" in line:
                    announced = True
                    planned += [(line["check"], case, path.resolve().parents[2].name) for case in line["planned"]]
                    if line.get("of") == 0:
                        empty.append(f"a test of the check {line['check']} has no case at all")
                else:
                    rows.append(line)
        if not announced:
            empty.append(f"{path} says of no case that it was planned")
    done = {(row["check"], row["input"]) for row in rows}
    rows += [{"check": check, "input": case, "format": case.split(":", 1)[1].rsplit("/", 1)[0], "module": module,
              "verdict": "error", "details": {"rules": 0, "broken": [], "judges": [], "measures": {},
                                              "error": NEVER_ENDED + ": its JVM died or was stopped"}}
             for check, case, module in planned if (check, case) not in done]
    rows.sort(key=lambda row: (row["check"], row["input"]))
    expected = {(check, case) for check, case, module in planned}
    counted = count(len(expected | done), rows)
    times = collections.Counter((row["check"], row["input"]) for row in rows)
    counted.repeated = [case for (check, case), number in sorted(times.items()) if number > 1]
    empty += [f"nobody planned {case} of the check {check}" for check, case in sorted(done - expected)]
    problems = empty + counted.problems(may_miss)
    if not rows:
        print(counted.line())
        print("\n".join("the run does not count: " + problem for problem in problems))
        return 1
    RESULTS.parent.mkdir(parents=True, exist_ok=True)
    with open(RESULTS, "w", encoding="utf-8", newline="\n") as out:
        out.writelines(json.dumps(row) + "\n" for row in rows)
    symptoms = known()
    numbered = collections.Counter()
    unnumbered = 0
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
            listed = f" [{broken['difference']}]" if "difference" in broken else ""
            if not listed:
                bug = next((entry.bug for entry in symptoms if entry.explains(row["check"], row["input"], broken["rule"],
                                                                             broken["message"].strip())), None)
                numbered[bug] += bug is not None
                unnumbered += bug is None
                listed = f" ({bug})" if bug else ""
            print(f"             {broken['rule']}: {broken['message']}{listed}")
            if "difference" in broken and broken.get("ceiling", 0) is None:
                print(f"             {broken['difference']} has no ceiling")
            if "difference" in broken and not broken["approved"]:
                unapproved[broken["difference"]] = unapproved.get(broken["difference"], 0) + 1
    counts = {verdict: sum(row["verdict"] == verdict for row in rows) for verdict in VERDICTS}
    marked, comes_back = unsteady(rows, fresh, complete) if control is None else (0, False)
    print(", ".join(f"{count} {verdict}" for verdict, count in counts.items())
          + (f"; {marked} of them unsteady" if marked else "") + f"; {RESULTS}")
    print(counted.line())
    if +numbered or unnumbered:
        print("broken rules of bugs with a number (known.tsv): " + (", ".join(
            f"{bug} ({count})" for bug, count in sorted((+numbered).items())) or "none")
            + f"; of none: {unnumbered}")
    if control:
        same, silent = unchanged(rows, control)
        print(f"{len(rows) - len(same) - len(silent)} of {len(rows)} cases changed with the planted bug")
        problems += [f"the control says nothing about {case}" for case in silent]
        if len(same) + len(silent) == len(rows):
            problems.append("a bug was planted, and no case changed")
    for problem in problems:
        print("the run does not count: " + problem)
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
    if not files and failed > counts["fail"] + counts["error"]:
        print(f"{failed - counts['fail'] - counts['error']} tests failed outside the cases: see the surefire reports")
        return 1
    return 1 if problems or counts["fail"] or counts["error"] or comes_back else 0


def main():
    # a console or a file of another encoding, as on Windows, must neither end the run nor lose a letter
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    runner = commands.add_parser("run", help="run the checks, then report")
    runner.add_argument("--check", help="one check, for example cost; all of them by default")
    runner.add_argument("--shard", help="<k>/<n>: one of n parts, k from 1")
    runner.add_argument("--case", help="a regular expression: the cases whose id it is found in")
    runner.add_argument("--offline", action="store_true", help="run Maven offline")
    runner.add_argument("maven", nargs="*", help="further Maven arguments, after --")
    reporter = commands.add_parser("report", help="sum up the reports of the last run")
    reporter.add_argument("--old", action="store_true", help=f"accept reports older than {MAX_AGE_HOURS} hours")
    reporter.add_argument("files", nargs="*", help="these reports instead, for example of a check that was run alone")
    for command in runner, reporter:
        command.add_argument("--may-miss", action="append", default=[], metavar="SKIP",
                             help="a skip this machine cannot help, as the report names it: <case>=<reason>, or"
                                  " <reason>=<number of cases>")
        command.add_argument("--control", metavar="REPORT",
                             help="the results of a run without the planted bug: at least one case must differ")
    arguments = parser.parse_args()
    if arguments.command == "run":
        died = run(arguments)
        verdict = report(control=arguments.control, may_miss=arguments.may_miss, fresh=arguments.control is None,
                         complete=not (arguments.shard or arguments.case or died or arguments.control))
        for problem in sorted(set(died)):
            print("the run is not complete: " + problem)
        sys.exit(1 if verdict or died else 0)
    sys.exit(report(arguments.files, arguments.control, arguments.may_miss, arguments.old))


if __name__ == "__main__":
    main()

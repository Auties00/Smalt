"""Checks that the reports of harness.py and quality.py survive an output that is no UTF-8 console, and that a rule only
some tries of a case broke is shown and fails when it comes back.

    python -m unittest discover -s tools/harness -p "test_*.py"
"""
import io
import json
import os
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import harness  # noqa: E402
import quality  # noqa: E402

MESSAGE = "written \u65e5\u672c \u2192 read \u00e4"


class OutputTest(unittest.TestCase):
    def test_report_on_windows(self):
        # what Python opens for a redirected output on Windows
        raw = io.BytesIO()
        output = io.TextIOWrapper(raw, encoding="cp1252", errors="strict")
        row = {"check": "reader", "input": "a", "format": "a", "module": "it", "verdict": "fail",
               "details": {"rules": 1, "looked": 1, "broken": [{"rule": "title", "message": MESSAGE}], "judges": [],
                           "measures": {}}}
        with tempfile.TemporaryDirectory() as directory:
            report = pathlib.Path(directory, "reader.jsonl")
            report.write_text(json.dumps({"check": "reader", "planned": ["a"]}) + "\n" + json.dumps(row) + "\n",
                              encoding="utf-8")
            with mock.patch.object(harness, "report_files", lambda: [report]), \
                    mock.patch.object(harness, "surefire_files", lambda: []), \
                    mock.patch.object(harness, "RESULTS", pathlib.Path(directory, "results.jsonl")), \
                    mock.patch.object(sys, "argv", ["harness.py", "report"]), \
                    mock.patch.object(sys, "stdout", output), self.assertRaises(SystemExit) as end:
                harness.main()
            output.flush()
        self.assertEqual(1, end.exception.code)
        self.assertIn(MESSAGE, raw.getvalue().decode("utf-8"))

    def test_quality(self):
        raw = io.BytesIO()
        output = io.TextIOWrapper(raw, encoding="cp1252", errors="strict")
        with mock.patch.object(sys, "argv", ["quality.py", "--help"]), mock.patch.object(sys, "stdout", output), \
                self.assertRaises(SystemExit):
            quality.main()
        self.assertEqual("utf-8", output.encoding)


class CountsTest(unittest.TestCase):
    """A run that tested nothing, or not all, must not look clean."""

    def report(self, planned, rows, *arguments, of=1, end="\n", second=None, control=None, days=0):
        """Returns the exit code and the output of harness.py report over one file, or over a second one too."""
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as directory:
            folder = pathlib.Path(directory, "it", "target", "harness")
            folder.mkdir(parents=True)
            file = folder / "reader-1.jsonl"
            lines = [json.dumps({"check": "reader", "of": of, "planned": planned})] + [
                json.dumps({"check": "reader", "input": case, "format": "a", "module": "it", "verdict": verdict,
                            "details": {"rules": rules, "looked": rules, "broken": [], "judges": [], "measures": {},
                                        **({"error": error} if error else {})}})
                for case, verdict, rules, error in rows]
            file.write_text("\n".join(lines) + end, encoding="utf-8")
            files = [file]
            if second is not None:
                files.append(folder / "reader-2.jsonl")
                files[1].write_text(second, encoding="utf-8")
            before = pathlib.Path(directory, "control.jsonl")
            before.write_text(file.read_text(encoding="utf-8") if control is None else control, encoding="utf-8")
            os.utime(file, (file.stat().st_mtime - days * 86_400,) * 2)
            with mock.patch.object(harness, "RESULTS", pathlib.Path(directory, "results.jsonl")), \
                    mock.patch.object(sys, "stdout", out):
                code = harness.report(files, **({"control": before} if "control" in arguments else {}),
                                      may_miss=[one for one in arguments if one != "control"])
        return code, out.getvalue()

    def test_a_case_nothing_looked_at_did_not_run(self):
        # planted: a case that says that it passed, and none of its rules compared anything
        real = self.report
        with mock.patch.object(json, "dumps", lambda value, *_, dump=json.dumps, **options: dump(
                {**value, "details": {**value["details"], "looked": 0}} if value.get("input") == "x:a/2" else value)):
            code, text = real(["x:a/1", "x:a/2"], [("x:a/1", "pass", 3, ""), ("x:a/2", "pass", 3, "")])
        self.assertEqual(0, code)
        self.assertIn("planned 2, run 1, skipped 1 (input:not-judged 1)", text)

    def test_all_ran(self):
        code, text = self.report(["x:a/1"], [("x:a/1", "pass", 3, "")])
        self.assertEqual(0, code)
        self.assertIn("planned 1, run 1, skipped 0, rejected 0, never ended 0", text)

    def test_a_case_that_does_not_apply_is_stated(self):
        code, text = self.report(["x:a/1", "x:a/2"], [("x:a/1", "pass", 3, ""), (
            "x:a/2", "skip", 0, "org.opentest4j.TestAbortedException: [input:no-judge] it says nothing")])
        self.assertEqual(0, code)
        self.assertIn("run 1, skipped 1 (input:no-judge 1)", text)

    def test_a_missing_tool_fails(self):
        rows = [("x:a/1", "pass", 3, ""), ("x:a/2", "skip", 0, "[oracle:mutagen-inspect] it is not on PATH")]
        code, text = self.report(["x:a/1", "x:a/2"], rows)
        self.assertEqual(1, code)
        self.assertIn("did not run: x:a/2=oracle:mutagen-inspect", text)
        self.assertEqual(0, self.report(["x:a/1", "x:a/2"], rows, "oracle:mutagen-inspect=1")[0])
        self.assertEqual(0, self.report(["x:a/1", "x:a/2"], rows, "x:a/2=oracle:mutagen-inspect")[0])
        for other in "oracle:mutagen-inspect", "oracle:mutagen-inspect=2", "oracle:*", "x:a/3=oracle:mutagen-inspect", "x:a/2=oracle:exiftool":
            self.assertEqual(1, self.report(["x:a/1", "x:a/2"], rows, other)[0], other)

    def test_a_report_that_lost_its_plan_fails(self):
        rows = [("x:a/1", "pass", 3, "")]
        for second in "", '{"check": "reader", "planned": ["x:a/7", "x:a', json.dumps({
                "check": "reader", "input": "x:a/9", "verdict": "pass", "details": {"rules": 1, "looked": 1, "broken": [],
                                                                                   "measures": {}}}):
            self.assertEqual(1, self.report(["x:a/1"], rows, second=second)[0], second)

    def test_an_old_report_fails(self):
        code, text = self.report(["x:a/1"], [("x:a/1", "pass", 3, "")], days=10)
        self.assertEqual(1, code)
        self.assertIn("is 10 days old", text)

    def test_an_excuse_that_is_not_used_fails(self):
        code, text = self.report(["x:a/1"], [("x:a/1", "pass", 3, "")], "x:a/1=oracle:ffprobe")
        self.assertEqual(1, code)
        self.assertIn("names no case that was skipped", text)

    def test_more_skipped_than_run_fails(self):
        cases = [f"x:a/{number}" for number in range(4)]
        for reason, excuse in ("oracle:ffprobe", ["oracle:ffprobe=3"]), ("input:none", []):
            rows = [(cases[0], "pass", 3, "")] + [(case, "skip", 0, f"[{reason}] no") for case in cases[1:]]
            code, text = self.report(cases, rows, *excuse)
            self.assertEqual(1, code, reason)
            self.assertIn("3 cases were skipped and only 1 ran", text)

    def test_an_unknown_reason_fails(self):
        rows = [("x:a/1", "pass", 3, ""), ("x:a/2", "skip", 0, "[weather:rain] no")]
        self.assertEqual(1, self.report(["x:a/1", "x:a/2"], rows)[0])

    def test_a_control_of_other_cases_fails(self):
        rows = [("x:a/1", "fail", 3, "")]
        for control in "", json.dumps({"check": "reader", "input": "x:b/1", "verdict": "pass",
                                       "details": {"rules": 3, "looked": 3, "broken": []}}):
            code, text = self.report(["x:a/1"], [("x:a/1", "pass", 3, "")], "control", control=control)
            self.assertEqual(1, code)
            self.assertIn("0 of 1 cases changed", text)

    def test_a_case_reported_twice_fails(self):
        self.assertEqual(1, self.report(["x:a/1"], [("x:a/1", "pass", 3, "")] * 2)[0])

    def test_a_run_that_was_stopped_fails(self):
        code, text = self.report(["x:a/1", "x:a/2", "x:a/3"], [("x:a/1", "pass", 3, "")], end="\n{\"check\": \"rea")
        self.assertEqual(1, code)
        self.assertIn("never ended 2", text)
        self.assertIn("2 of 3 planned cases never ended", text)

    def test_a_filter_without_a_case_fails(self):
        code, text = self.report([], [], of=44)
        self.assertEqual(1, code)
        self.assertIn("no case was planned", text)

    def test_every_case_skipped_fails(self):
        code, text = self.report(["x:a/1"], [("x:a/1", "skip", 0, "[input:none] nothing to do")])
        self.assertEqual(1, code)
        self.assertIn("no case ran", text)

    def test_a_planted_bug_that_changes_nothing_fails(self):
        code, text = self.report(["x:a/1"], [("x:a/1", "pass", 3, "")], "control")
        self.assertEqual(1, code)
        self.assertIn("0 of 1 cases changed", text)


class UnsteadyTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = pathlib.Path(directory.name)

    def run_of(self, broken, cases=100, fresh=True, verdict="pass", first=0):
        """Reports a run in which some cases broke the rule "ends" once; returns the exit code and the output."""
        rows = [{"check": "players", "input": f"play:hls/{case}", "format": "hls", "module": "it", "verdict": verdict,
                 "details": {"rules": 1, "looked": 1, "broken": [], "judges": [], "measures": {"unsteady": {"ends": {
                     "broken": "stopped at 3 of 12", "held": "stopped at 12 of 12", "reference": "holds"}}}
                     if case in broken else {}}} for case in range(first, first + cases)]
        path = self.directory / "players.jsonl"
        plan = {"check": "players", "of": len(rows), "planned": [row["input"] for row in rows]}
        path.write_text("".join(json.dumps(row) + "\n" for row in [plan] + rows), encoding="utf-8")
        output = io.StringIO()
        with mock.patch.object(harness, "report_files", lambda: [path]), \
                mock.patch.object(harness, "surefire_files", lambda: []), \
                mock.patch.object(harness, "RESULTS", self.directory / "results.jsonl"), \
                mock.patch.object(harness, "HISTORY", self.directory / "unsteady.json"), \
                mock.patch.object(sys, "stdout", output):
            code = harness.report(fresh=fresh)
        return code, output.getvalue()

    def test_once_is_shown(self):
        code, output = self.run_of({7})
        self.assertEqual(0, code)
        self.assertIn("UNSTEADY   players  play:hls/7  ends\n", output)
        for text in ("broken: stopped at 3 of 12", "held: stopped at 12 of 12", "reference: holds",
                     "1 of them unsteady"):
            self.assertIn(text, output)

    def test_twice_in_a_row_fails(self):
        self.run_of({7})
        code, output = self.run_of({7})
        self.assertEqual(1, code)
        self.assertIn("play:hls/7  ends: FAILS", output)
        # the report of the same run again says the same
        self.assertEqual(1, self.run_of({7}, fresh=False)[0])

    def test_reported_again_is_one_run(self):
        self.run_of({7})
        self.assertEqual(0, self.run_of({7}, fresh=False)[0])

    def test_a_steady_run_between(self):
        self.run_of({7})
        self.run_of(set())
        self.assertEqual(0, self.run_of({7})[0])

    def test_another_shard_between(self):
        self.run_of({7})
        self.run_of(set(), cases=5)
        self.assertEqual(1, self.run_of({7})[0])

    def test_share(self):
        self.assertEqual(0, self.run_of({1, 2, 3, 4, 5})[0])
        code, output = self.run_of({11, 12, 13, 14, 15, 16})
        self.assertEqual(1, code)
        self.assertIn("6 of 100 cases are unsteady", output)

    def test_share_of_all_shards(self):
        self.run_of(set())
        self.assertEqual(0, self.run_of({100, 101}, cases=20, first=100)[0])

    def test_a_skipped_case_keeps_its_history(self):
        self.run_of({7})
        self.run_of(set(), verdict="skip")
        self.assertEqual(1, self.run_of({7})[0])


class KnownTest(unittest.TestCase):
    def test_a_line_takes_its_symptom_and_not_the_one_beside_it(self):
        entries = harness.known()
        self.assertTrue(entries)
        for entry in entries:
            for text, bugs in ((entry.example, [entry.bug]), (entry.beside, [])):
                case, rule, message = text.split(" | ")
                self.assertEqual(bugs, [other.bug for other in entries if other.explains(
                    entry.check, case, rule, message)], text)

    def test_a_known_bug_is_named_and_fails(self):
        entry = harness.known()[0]
        rows = [{"check": entry.check, "input": case, "format": "a", "module": "it", "verdict": "fail", "details": {
            "rules": 1, "looked": 1, "judges": [], "measures": {}, "broken": [{"rule": rule, "message": message}]}}
            for case, rule, message in (entry.example.split(" | "), ("b", "title", "lost"))]
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as directory:
            report = pathlib.Path(directory, "reader.jsonl")
            report.write_text("\n".join(map(json.dumps, [{"check": entry.check, "planned": [row["input"] for row in
                                                                                          rows]}] + rows)), encoding="utf-8")
            with mock.patch.object(harness, "RESULTS", pathlib.Path(directory, "results.jsonl")), \
                    mock.patch.object(harness, "HISTORY", pathlib.Path(directory, "unsteady.json")), \
                    mock.patch.object(sys, "stdout", output):
                self.assertEqual(1, harness.report([report]))
        self.assertIn(f"({entry.bug})", output.getvalue())
        self.assertIn(f"{entry.bug} (1); of none: 1", output.getvalue())


class ClassesTest(unittest.TestCase):
    def test_classes_of_a_check(self):
        self.assertEqual(["CacheTest", "UselessRunTest", "WorkloadOutputTest"], harness.test_classes("training")["aot"])
        self.assertEqual({"it", "desktop"}, set(harness.test_classes("cost")))


if __name__ == "__main__":
    unittest.main()

"""Checks the failed-test gate of builds that ignore test failures (skips.py failures), and its wrapper script.

    python -m unittest discover -s tools/testdata -p "test_*.py"
"""
import contextlib
import io
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import skips  # noqa: E402

REPORT = """<testsuite name="com.example.ATest">
  <testcase classname="com.example.ATest" name="passes"/>
  <testcase classname="com.example.ATest" name="skips"><skipped message="[simd:disabled] no"/></testcase>
  <testcase classname="com.example.ATest" name="fails(int)[3]"><failure message="expected: 1 | but was: 2&#10;more"/></testcase>
  <testcase classname="com.example.ATest$Inner" name="breaks"><error type="java.io.IOException">java.io.IOException: gone
    at x</error></testcase>
</testsuite>
"""
PASSED = '<testsuite name="com.example.BTest"><testcase classname="com.example.BTest" name="passes"/></testsuite>\n'
IGNORED = '[ERROR] See /root/core/target/surefire-reports for the individual test results.\n'


class FailuresTest(unittest.TestCase):
    def setUp(self):
        self.root = pathlib.Path(tempfile.mkdtemp(prefix='failures-'))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.environment = dict(os.environ)
        self.addCleanup(self.restore)
        os.environ.pop('GITHUB_ACTIONS', None)
        os.environ.pop('GITHUB_STEP_SUMMARY', None)

    def restore(self):
        os.environ.clear()
        os.environ.update(self.environment)

    def report(self, module, name, text):
        directory = self.root / module / 'target' / 'surefire-reports'
        directory.mkdir(parents=True, exist_ok=True)
        path = directory / ('TEST-%s.xml' % name)
        path.write_text(text, encoding='utf-8')
        return path

    def run_gate(self, *extra):
        output = io.StringIO()
        argv, sys.argv = sys.argv, ['skips.py', 'failures', '--root', str(self.root), *extra]
        try:
            with contextlib.redirect_stdout(output):
                return skips.main(), output.getvalue()
        finally:
            sys.argv = argv

    def test_lists_failures_and_errors_of_every_module(self):
        self.report('core', 'A', REPORT)
        self.report('audio', 'B', PASSED)
        self.report('video', 'C', REPORT.replace('ATest', 'CTest'))
        summary = self.root / 'summary.md'
        os.environ.update(GITHUB_ACTIONS='true', GITHUB_STEP_SUMMARY=str(summary))
        status, output = self.run_gate()
        self.assertEqual(1, status)
        self.assertIn('4 failed tests:', output)
        self.assertIn('core  com.example.ATest.fails(int)[3]\n      expected: 1 | but was: 2\n', output)
        self.assertIn('video  com.example.CTest$Inner.breaks\n      java.io.IOException: gone\n', output)
        self.assertEqual(4, output.count('::error title=Failed test in '))
        self.assertIn('| `core` | `com.example.ATest.fails(int)[3]` | `expected: 1 \\| but was: 2` |',
                      summary.read_text(encoding='utf-8'))

    def test_passes_without_failures(self):
        self.report('audio', 'B', PASSED)
        self.assertEqual((0, 'no failed test\n'), self.run_gate())

    def test_leaves_out_the_reports_of_an_earlier_build(self):
        old = self.report('core', 'A', REPORT)
        os.utime(old, (1_000_000, 1_000_000))
        self.assertEqual(0, self.run_gate('--since', str(int(time.time()) - 60))[0])

    def test_fails_on_a_failure_that_no_report_holds(self):
        self.report('audio', 'B', PASSED)
        log = self.root / 'build.log'
        for line in (IGNORED, '[ERROR] There was a timeout in the fork\n'):
            with self.subTest(line=line):
                log.write_text('[INFO] Running\n' + line, encoding='utf-8')
                status, output = self.run_gate('--log', str(log))
                self.assertEqual(1, status)
                self.assertIn(line.strip(), output)

    def test_an_unreadable_report_fails(self):
        self.report('core', 'A', REPORT[:80])
        status, output = self.run_gate()
        self.assertEqual(1, status)
        self.assertIn('the report cannot be parsed', output)


@unittest.skipIf(os.name == 'nt', 'runs the script with a POSIX shell and a stand-in for mvn')
class WrapperTest(unittest.TestCase):
    """Runs .github/scripts/mvn-tests.sh with a stand-in for mvn on PATH."""

    def run_script(self, body):
        with tempfile.TemporaryDirectory(prefix='mvn-tests-') as directory:
            root = pathlib.Path(directory)
            (root / 'bin').mkdir()
            (root / 'tools' / 'testdata').mkdir(parents=True)
            for name in ('skips.py', 'skip-baseline.tsv'):
                shutil.copy(HERE / name, root / 'tools' / 'testdata' / name)
            (root / 'core' / 'target' / 'surefire-reports').mkdir(parents=True)
            (root / 'report.xml').write_text(REPORT, encoding='utf-8')
            mvn = root / 'bin' / 'mvn'
            mvn.write_text('#!/bin/sh\necho "args: $*"\n' + body, encoding='utf-8')
            mvn.chmod(0o755)
            (root / 'bin' / 'python').symlink_to(sys.executable)
            environment = dict(os.environ, PATH='%s:%s' % (root / 'bin', os.environ['PATH']), RUNNER_TEMP=directory)
            environment.pop('GITHUB_STEP_SUMMARY', None)
            script = HERE.parents[1] / '.github' / 'scripts' / 'mvn-tests.sh'
            completed = subprocess.run(['bash', str(script), 'verify', '-Dtest=A B'], cwd=root, env=environment,
                                       capture_output=True, text=True)
            return completed.returncode, completed.stdout

    def test_a_passing_build_passes(self):
        status, output = self.run_script('exit 0\n')
        self.assertEqual(0, status)
        self.assertIn('args: -B -ntp -fae -Dmaven.test.failure.ignore=true verify -Dtest=A B\n', output)

    def test_an_ignored_failure_fails(self):
        status, output = self.run_script('cp report.xml core/target/surefire-reports/TEST-A.xml\nexit 0\n')
        self.assertEqual(1, status)
        self.assertIn('2 failed tests:', output)

    def test_a_broken_build_keeps_its_status(self):
        self.assertEqual(3, self.run_script('exit 3\n')[0])


if __name__ == '__main__':
    unittest.main()

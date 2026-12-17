"""Checks which passed case covers a skipped one (skips.py cover).

    python -m unittest discover -s tools/testdata -p "test_*.py"
"""
import pathlib
import sys
import unittest

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import skips  # noqa: E402

CLASS = 'com.example.ATest'
DISPLAY = 'the live tests of A'


def row(job, case, name, reason='', status=None, cls=CLASS):
    return skips.Outcome(job, 'core', cls, case, name, status or ('skipped' if reason else 'passed'), reason)


def holes(*rows, evidence=()):
    return [hole.name for hole in skips.cover(list(rows), list(evidence), {'platform'})]


class CoverTest(unittest.TestCase):
    def test_the_same_case_of_another_job(self):
        skipped = row('windows', DISPLAY, 'reads', 'platform:linux')
        self.assertEqual(['reads'], holes(skipped))
        self.assertEqual(['reads'], holes(skipped, row('windows', DISPLAY, 'reads')))
        self.assertEqual(['reads'], holes(skipped, row('linux', DISPLAY, 'writes')))
        self.assertEqual([], holes(skipped, row('linux', DISPLAY, 'reads')))
        self.assertEqual([], holes(skipped, evidence=[row('linux', DISPLAY, 'reads')]))

    def test_a_parameterized_method_its_class_disabled(self):
        skipped = row('windows', CLASS, 'moved(Kind)', 'platform:linux')
        self.assertEqual([], holes(skipped, row('linux', DISPLAY, 'moved(Kind)[1]')))
        self.assertEqual(['moved(Kind)'], holes(skipped, row('windows', DISPLAY, 'moved(Kind)[1]')))
        self.assertEqual(['moved(Kind)'], holes(skipped, row('linux', DISPLAY, 'moved(int)[1]')))
        self.assertEqual(['moved(Kind)'], holes(skipped, row('linux', DISPLAY, 'moved(Kind)[1]', status='failed')))
        self.assertEqual(['moved(Kind)'],
                         holes(skipped, row('linux', DISPLAY, 'moved(Kind)[1]', cls='com.example.BTest')))

    def test_an_invocation_needs_the_same_invocation(self):
        skipped = row('windows', DISPLAY, 'moved(Kind)[2]', 'platform:linux')
        self.assertEqual(['moved(Kind)[2]'], holes(skipped, row('linux', DISPLAY, 'moved(Kind)[1]')))
        self.assertEqual([], holes(skipped, row('linux', DISPLAY, 'moved(Kind)[2]')))


if __name__ == '__main__':
    unittest.main()

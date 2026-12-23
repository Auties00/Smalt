#!/usr/bin/env python3
"""Tests of fuzz.py: its summary, over directories laid out as ClusterFuzzLite and "budget" leave them, the input limits
and seeds of the targets, and a run, with a stand-in for the fuzzer."""
import contextlib
import hashlib
import io
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import fuzz

TRACE = """INFO: something
== Java Exception: java.lang.IllegalStateException: a | `bad` <b> message 100%
\tat java.base/java.util.Objects.check(Objects.java:1)
\tat com.github.auties00.smalt.testkit.fuzz.FuzzRun.step(FuzzRun.java:61)
\tat com.github.auties00.smalt.container.Parser.read(Parser.java:7)
\tat com.github.auties00.smalt.fuzz.DemuxerFuzzTest.mp4(DemuxerFuzzTest.java:30)
"""


class SummaryTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def put(self, path, text):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding='utf-8', newline='')

    def test_cluster_fuzz_lite(self):
        self.put('smalt_core_DemuxerFuzzTest_mp4/address/crash-12', 'input')
        self.put('smalt_core_DemuxerFuzzTest_mp4/address/crash-12.summary', TRACE)
        self.assertEqual([('core:DemuxerFuzzTest.mp4', "java.lang.IllegalStateException: a ' 'bad' 'b' message 100%",
                           'container.Parser.read(Parser.java:7)', 'crash-12')], fuzz.collect([self.root]))

    def test_downloaded_artifact_and_budget(self):
        self.put('crashes-smalt_image_ImageFuzzTest_png/address/timeout-3', 'input')
        self.put('crashes-smalt_image_ImageFuzzTest_png/address/timeout-3.summary',
                 '==7== ERROR: libFuzzer: timeout after 26 seconds\n')
        self.put('smalt_audio_AudioFuzzTest_mp3/findings/oom-4', 'input')
        self.put('smalt_audio_AudioFuzzTest_mp3/fuzz.log', TRACE)
        self.put('smalt_audio_AudioFuzzTest_mp3/findings/slow-unit-5', 'input')
        self.assertEqual([('image:ImageFuzzTest.png', 'timeout: timeout after 26 seconds', '', 'timeout-3'),
                          ('audio:AudioFuzzTest.mp3', "java.lang.IllegalStateException: a ' 'bad' 'b' message 100%",
                           'container.Parser.read(Parser.java:7)', 'oom-4')], fuzz.collect([self.root]))

    def test_saved_inputs_are_left_out(self):
        self.put('smalt_core_PcmFuzzTest_pcm/address/crash-1', 'saved')
        self.put('smalt_core_PcmFuzzTest_pcm/address/crash-2', 'new')
        saved = {hashlib.sha1(b'saved').hexdigest()}
        self.assertEqual(['crash-2'], [row[3] for row in fuzz.collect([self.root], saved)])

    def test_page_and_annotations(self):
        self.put('smalt_core_DemuxerFuzzTest_mp4/address/crash-12', 'input')
        self.put('smalt_core_DemuxerFuzzTest_mp4/address/crash-12.summary', TRACE)
        page = self.root / 'page.md'
        out = io.StringIO()
        with mock.patch.dict(os.environ, GITHUB_STEP_SUMMARY=str(page)), contextlib.redirect_stdout(out):
            fuzz.summarize([self.root], 'error', 'Findings')
        self.assertIn('### Findings: 1', page.read_text(encoding='utf-8'))
        self.assertIn('| `core:DemuxerFuzzTest.mp4` |', page.read_text(encoding='utf-8'))
        self.assertIn('::error title=Fuzzing finding::core:DemuxerFuzzTest.mp4: java.lang.IllegalStateException: '
                      "a ' 'bad' 'b' message 100%25 at container.Parser.read(Parser.java:7)", out.getvalue())

    def test_nothing_found(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            fuzz.summarize([self.root], 'error', 'Findings')
        self.assertEqual('no findings\n', out.getvalue())



class InputLimitsTest(unittest.TestCase):
    def test_every_target_has_a_limit_and_a_reason(self):
        rows = [line.split('\t') for line in fuzz.TARGETS_FILE.read_text(encoding='utf-8').splitlines()
                if not line.startswith('#')]
        self.assertEqual([target.name for target in fuzz.discover()], [row[0] for row in rows])
        for name, size, reason in rows:
            self.assertGreaterEqual(int(size), 4096, name)
            self.assertTrue(reason, name)

    def test_the_committed_inputs_fit(self):
        # libFuzzer cuts a longer seed to the limit, which breaks it
        for target in fuzz.discover():
            for directory in (target.inputs, target.regressions):
                if directory.is_dir():
                    for path in directory.iterdir():
                        self.assertLessEqual(path.stat().st_size, target.max_len, path)

    def test_seed_tables_name_targets(self):
        names = {target.name for target in fuzz.discover()}
        self.assertEqual(set(), set(fuzz.SEED_EXTENSIONS) - names)
        self.assertEqual(set(), set(fuzz.SEED_CODECS) - names)


class SeedsTest(unittest.TestCase):
    def test_vectors_that_fit_spread_over_their_sizes(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.dict(os.environ, SMALT_TESTDATA=directory), \
                mock.patch.dict(fuzz.listing.read, clear=True), contextlib.redirect_stdout(io.StringIO()):
            vectors = Path(directory) / 'vectors'
            vectors.mkdir()
            target = next(target for target in fuzz.discover() if target.name == 'core:DemuxerFuzzTest.mpegAudio')
            for size in list(range(100, 200)) + [0, target.max_len, target.max_len + 1]:
                (vectors / f'{size:08}.mp3').write_bytes(bytes(size))
            (vectors / 'other.wav').write_bytes(b'RIFF')
            sizes = [path.stat().st_size for path in fuzz.vector_seeds(target)]
            self.assertEqual(fuzz.MAX_EXTRA_SEEDS, len(set(sizes)))
            self.assertEqual((100, target.max_len), (min(sizes), max(sizes)))
            out = Path(directory) / 'out'
            fuzz.export_vectors([target], out)
            self.assertEqual(sorted(sizes), sorted(path.stat().st_size for path in (out / 'vectors').iterdir()))

    def test_an_export_without_vectors_fails(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.dict(os.environ, SMALT_TESTDATA=directory):
            with self.assertRaises(SystemExit):
                fuzz.export_vectors(fuzz.discover(), Path(directory) / 'out')


# A stand-in for the fuzzer: replays for a while, then fuzzes until the stop file holds something.
FUZZER = """
import pathlib, sys, time
stop = pathlib.Path(next(a[len('-stop_file='):] for a in sys.argv if a.startswith('-stop_file=')))
prefix = next(a[len('-artifact_prefix='):] for a in sys.argv if a.startswith('-artifact_prefix='))
mode = sys.argv[1]
# Jazzer stops after five minutes unless it is given a time
assert any(a.startswith('-max_total_time=') for a in sys.argv)
print('INFO: seed corpus: files: 3 min: 1b max: 9b total: 12b rss: 64Mb', flush=True)
time.sleep(1.5)
if mode == 'dead':
    sys.exit(0)
if mode == 'stuck':
    time.sleep(60)
print('#4\\tINITED cov: 10 ft: 20 corp: 3/12b exec/s: 2 rss: 65Mb', flush=True)
while not (stop.exists() and stop.read_text()):
    time.sleep(0.05)
if mode == 'timeout':
    pathlib.Path(prefix + 'timeout-1').write_text('slow')
    sys.exit(70)
if mode == 'again':
    print('== Java Exception: java.lang.AssertionError: known')
    pathlib.Path(prefix + 'crash-1').write_text('known')
if mode != 'idle':
    print('#9\\tNEW    cov: 12 ft: 22 corp: 4/20b lim: 9 exec/s: 5 rss: 65Mb L: 8/9 MS: 1 Custom-')
print('stat::number_of_executed_units: ' + ('4' if mode == 'idle' else '104'))
"""


class RunTest(unittest.TestCase):
    def fuzz(self, mode, seconds=1):
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / 'fuzzer.py'
            script.write_text(FUZZER)
            target = next(target for target in fuzz.discover() if target.name == 'core:PcmFuzzTest.pcm')
            old = Path(directory) / 'work' / target.slug / 'findings' / 'crash-1'
            old.parent.mkdir(parents=True)
            old.write_text('known')
            os.utime(old, (1, 1))
            with mock.patch.object(fuzz, 'WORK', Path(directory) / 'work'), \
                    mock.patch.object(fuzz, 'command', lambda _, arguments, memory: [sys.executable, str(script), mode]
                                      + arguments):
                return fuzz.fuzz(target, seconds, 25, 256)

    def test_the_replay_is_not_fuzzing_time(self):
        result = self.fuzz('normal', 2)
        self.assertEqual('', fuzz.status(result))
        self.assertGreater(result['replay'], 1)
        self.assertGreater(result['fuzzing'], 1.9)
        self.assertEqual((4, 100, 1, 10, 12), tuple(result[name] for name in ('replayed', 'new', 'added', 'cov_start',
                                                                              'cov')))

    def test_a_run_without_a_new_input_fails(self):
        self.assertEqual('no new input tried', fuzz.status(self.fuzz('idle')))

    def test_a_run_that_ends_early_fails(self):
        self.assertEqual('fuzzed for 0 of 1 s', fuzz.status(self.fuzz('dead')))

    def test_a_finding_of_an_earlier_run_found_again_fails(self):
        # Jazzer exits with 0 after a finding when it is told to go on
        self.assertEqual('1 findings (exit 0)', fuzz.status(self.fuzz('again')))

    def test_a_timeout_fails(self):
        result = self.fuzz('timeout')
        self.assertEqual(['timeout-1'], [path.name for path in result['findings']])
        self.assertEqual('1 findings (exit 70)', fuzz.status(result))

    def test_a_replay_without_end_is_stopped(self):
        with mock.patch.object(fuzz, 'MAX_REPLAY_SECONDS', 3):
            self.assertIn('did not finish', fuzz.status(self.fuzz('stuck')))

    def test_accepted_exceptions_are_named(self):
        self.assertTrue(all(name and reason for name, reason in fuzz.unapproved()))


if __name__ == '__main__':
    unittest.main()

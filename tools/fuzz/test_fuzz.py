#!/usr/bin/env python3
"""Tests of fuzz.py: its summary, over directories laid out as ClusterFuzzLite and "budget" leave them, the input limits
and seeds of the targets, and a run, with a stand-in for the fuzzer."""
import copy
import concurrent.futures
import contextlib
import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import fuzz
import unchanged
import table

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
            self.assertGreaterEqual(int(size), 1 if name.startswith('it:') else 4096, name)
            self.assertTrue(reason, name)

    def test_the_committed_inputs_fit(self):
        # libFuzzer cuts a longer seed to the limit, which breaks it
        for target in fuzz.discover():
            for directory in (target.inputs,) if target.structured else (target.inputs, target.regressions):
                if directory.is_dir():
                    for path in directory.iterdir():
                        self.assertLessEqual(path.stat().st_size, target.max_len, path)

    def test_seed_tables_name_targets(self):
        names = {target.name for target in fuzz.discover()}
        self.assertEqual(set(), set(fuzz.SEED_EXTENSIONS) - names)
        self.assertEqual(set(), set(fuzz.SEED_CODECS) - names)


class StructuredTest(unittest.TestCase):
    def test_they_are_taken_only_where_they_can_run(self):
        targets = fuzz.discover()
        structured = [target.name for target in targets if target.structured]
        self.assertEqual(['damage', 'media', 'picture', 'writer'],
                         sorted(name.split('.')[1] for name in structured))
        self.assertEqual(set(structured), {t.name for t in targets} - {t.name for t in fuzz.select(targets, None)})
        self.assertEqual(targets, fuzz.select(targets, None, True))
        shards = [target for k in range(4) for target in fuzz.select(targets, f'shard={k}/4')]
        self.assertFalse([target for target in shards if target.structured])
        self.assertEqual(structured, [target.name for target in fuzz.select(targets, 'it')])

    def test_the_page_names_known_bugs_and_silent_judges(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / 'smalt_it_StructuredFuzzTest_media' / 'structured' / 'media.json'
            report.parent.mkdir(parents=True)
            report.write_text('{"domain":"media","seconds":100.0,"inputs":400,"judged":{"sample":25},"judges":{},'
                              '"skips":{"[input:not-built]":3},"known":{"H23":{"count":7,"signature":"mp4/x/y"}}}')
            page = '\n'.join(fuzz.structured_lines([directory]))
            self.assertIn('| `media` | 400 | NOT STATED | 4.0 | 25 sample | NONE ANSWERED | [input:not-built] 3 |', page)
            self.assertIn('| H23 | 7 | `mp4/x/y` |', page)
            self.assertIn('Left out: NOT STATED.', page)
            report.write_text('{"domain":"media","seconds":100.0,"inputs":400,"judged":{},"judges":{},"skips":{},'
                              '"known":{},"checks":{"read: demux":390},"leftOut":{},'
                              '"hollow":{"[input:not-judged]":4,"[input:not-built]":6}}')
            page = '\n'.join(fuzz.structured_lines([directory]))
            self.assertIn('each ran on: read: demux 390. Left out: none.', page)
            self.assertIn('| `media` | 400 | 10, [input:not-judged] 4, [input:not-built] 6 | 4.0 |', page)
            self.assertEqual([], fuzz.structured_lines([Path(directory) / 'none']))


    def test_a_run_of_bytes_says_that_it_is_reduced(self):
        targets = fuzz.discover()
        self.assertIn('This was a reduced run of their checks', fuzz.sampling_line(targets))
        self.assertEqual('', fuzz.sampling_line([target for target in targets if target.structured]))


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

    def test_a_run_whose_coverage_does_not_grow_fails(self):
        still = self.fuzz('normal') | {'added': 0, 'cov_start': 12, 'cov': 12}
        self.assertEqual('the coverage stayed at 12, and no earlier run says that this is all', fuzz.status(still))
        # it has reached its code before
        self.assertEqual('', fuzz.status(still | {'usual': 13.0}))
        self.assertEqual('the coverage stayed at 1, usual is 13', fuzz.status(still | {'cov_start': 1, 'cov': 1,
                                                                                      'usual': 13.0}))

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

    def prune(self, script, names):
        """Returns the corpus left by a pruning, with a stand-in that gets the new directory and the old one."""
        with tempfile.TemporaryDirectory() as directory, contextlib.redirect_stdout(io.StringIO()):
            stand_in = Path(directory) / 'pruner.py'
            stand_in.write_text('import pathlib, shutil, sys\nnew, old = map(pathlib.Path, sys.argv[1:3])\n'
                                'assert "-merge=1" in sys.argv\n' + script)
            target = next(target for target in fuzz.discover() if target.name == 'core:PcmFuzzTest.pcm')
            with mock.patch.object(fuzz, 'WORK', Path(directory) / 'work'), \
                    mock.patch.object(fuzz, 'command', lambda _, arguments, memory: [sys.executable, str(stand_in)]
                                      + arguments):
                (target.work / 'corpus').mkdir(parents=True)
                for name in names:
                    (target.work / 'corpus' / name).write_text(name)
                fuzz.prune(target, 25, 256)
                self.assertFalse((target.work / 'corpus.pruned').exists())
                return sorted(path.name for path in (target.work / 'corpus').iterdir()), \
                    (target.work / 'pruned').exists()

    def test_pruning_replaces_the_corpus_only_when_it_ends_well(self):
        names = [f'x{number:02}' for number in range(fuzz.PRUNED_AT_ONCE)]
        most = '[shutil.copy(path, new) for path in sorted(old.iterdir())[1:]]; '
        self.assertEqual((names[1:], True), self.prune(most, names))
        self.assertEqual((names, False), self.prune(most + 'sys.exit(77)', names))
        # a pruning that keeps nothing would throw the corpus away
        self.assertEqual((names, False), self.prune('', names))

    def test_a_small_corpus_is_not_pruned(self):
        names = [f'x{number:02}' for number in range(fuzz.PRUNED_AT_ONCE - 1)]
        self.assertEqual((names, False), self.prune('[shutil.copy(path, new) for path in old.iterdir()]', names))

    def test_a_corpus_that_loses_most_of_its_inputs_at_once_stays(self):
        names = [f'x{number:02}' for number in range(fuzz.PRUNED_AT_ONCE)]
        keep = '[shutil.copy(path, new) for path in sorted(old.iterdir())[:{}]]'
        self.assertEqual((names, False), self.prune(keep.format(fuzz.PRUNED_AT_ONCE * 2 // 5 - 1), names))
        self.assertEqual((names[:fuzz.PRUNED_AT_ONCE * 2 // 5], True), self.prune(
            keep.format(fuzz.PRUNED_AT_ONCE * 2 // 5), names))

    def test_pruning_leaves_the_statistics_of_the_fuzzing(self):
        target = next(target for target in fuzz.discover() if target.structured)
        lines = []

        def record(line, **_):
            lines.append(line)
            return subprocess.Popen([sys.executable, '-c', ''])

        with tempfile.TemporaryDirectory() as directory, contextlib.redirect_stdout(io.StringIO()), \
                mock.patch.object(fuzz, 'WORK', Path(directory)), mock.patch.object(fuzz, 'start', record), \
                mock.patch.object(fuzz, 'classpath', lambda _: ['classes']), \
                mock.patch.object(fuzz, 'java', lambda: 'java'):
            (target.work / 'corpus').mkdir(parents=True)
            for number in range(fuzz.PRUNED_AT_ONCE):
                (target.work / 'corpus' / str(number)).write_text(str(number))
            fuzz.prune(target, 25, 256)
            fuzzing = fuzz.command(target, [], 256)
        out = [option for option in lines[0] if option.startswith('-Dsmalt.structured.out=')]
        self.assertEqual(1, len(out))
        self.assertNotIn(out[0], fuzzing)

    def test_the_processes_of_a_merge_know_the_target(self):
        target = next(target for target in fuzz.discover() if target.structured)
        line = fuzz.command(target, ['-merge=1'], cp='classes', java_binary='java')
        options = [option for option in fuzz.for_children(line) if option.startswith('-Djazzer.')]
        self.assertEqual(sorted(option[2:] for option in line if option.startswith('--') and '=' in option
                                and not option.startswith('--enable')), sorted(o[len('-Djazzer.'):] for o in options))
        self.assertIn(f'-Djazzer.target_class={target.qualified}', options)

    @unittest.skipIf(os.name == 'nt', 'Windows sends no signal another process could handle')
    def test_a_runner_that_is_stopped_ends_its_fuzzers(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            (work / 'child.py').write_text(
                # libFuzzer merges in a process of its own
                'import os, pathlib, subprocess, sys, time\n'
                'pathlib.Path(sys.argv[1], f"pid-{os.getpid()}").touch()\n'
                'if len(sys.argv) == 2: subprocess.Popen([sys.executable, *sys.argv, "inner"])\ntime.sleep(60)\n')
            (work / 'runner.py').write_text(
                f'import sys\nsys.path.insert(0, {str(Path(fuzz.__file__).parent)!r})\nimport fuzz\n'
                f'fuzz.command = lambda *_: [sys.executable, {str(work / "child.py")!r}, {directory!r}]\n'
                'fuzz.main()\n')
            runner = subprocess.Popen([sys.executable, str(work / 'runner.py'), 'budget', '--no-build', '--no-seeds',
                                       '--jobs', '2', '--select', 'core:PcmFuzzTest.pcm,core:GainMapFuzzTest.iso'],
                                      env=os.environ | {'SMALT_FUZZ_WORK': str(work / 'work')})
            for _ in range(200):
                if len(list(work.glob('pid-*'))) == 4:
                    break
                time.sleep(0.1)
            children = [int(path.name[4:]) for path in work.glob('pid-*')]
            self.assertEqual(4, len(children))
            runner.terminate()
            self.assertEqual(143, runner.wait(20))
            time.sleep(0.5)
            for child in children:
                state = Path(f'/proc/{child}/stat')
                # a child nobody waits for any more stays as a zombie until init takes it
                self.assertTrue(not state.exists() or state.read_text().split()[2] == 'Z', f'{child} still runs')

    def test_accepted_exceptions_are_named(self):
        self.assertTrue(all(name and reason for name, reason in fuzz.unapproved()))


class BatchTest(unittest.TestCase):
    """A list of descriptions that was rejected, stopped or not touched by a planted bug must not look clean."""

    def run_batch(self, lines, rows, *arguments, code=0, control=None):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            (directory / 'list').write_text('\n'.join(lines), encoding='utf-8')
            out = directory / 'out.jsonl'

            def tool(command, *_):
                text = [json.dumps({'planned': [line.split('\t')[0] for line in lines]})] + [json.dumps(row) for row in rows]
                Path(command[2]).write_text('\n'.join(text) + '\n', encoding='utf-8')
                return subprocess.CompletedProcess(command, code, 'stopped' if code else '')
            more = []
            if control is not None:
                (directory / 'control').write_text('\n'.join(json.dumps(row) for row in control), encoding='utf-8')
                more = ['--control', str(directory / 'control'), '--planted', 'x']
            printed = io.StringIO()
            with mock.patch.object(fuzz, 'structured_tool', tool), mock.patch.object(fuzz, 'WORK', directory), \
                    mock.patch.object(sys, 'argv', ['fuzz.py', 'batch', str(directory / 'list'), '--out', str(out)] + more
                                      + list(arguments)), \
                    contextlib.redirect_stdout(printed), self.assertRaises(SystemExit) as end:
                fuzz.main()
        return end.exception.code, printed.getvalue()

    @staticmethod
    def ran(text, *failures, skips=()):
        return {'input': text, 'steps': 3, 'rules': 9, 'looked': 9, 'skips': list(skips), 'checks': {'read: demux': 1}, 'leftOut': [],
                'failures': [{'bug': bug, 'signature': 'a/b/c', 'message': 'm'} for bug in failures]}

    def test_all_ran(self):
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), self.ran('b', 'H5')])
        self.assertEqual(0, code)
        self.assertIn('planned 2, run 2, skipped 0, rejected 0, never ended 0, planted but unchanged none planted', text)

    def test_the_plans_of_all_processes_count(self):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / 'out.jsonl'
            file.write_text('\n'.join(json.dumps(line) for line in ({'planned': ['a', 'b']}, self.ran('a'), {'planned': ['c']},
                                                                    self.ran('c'))), encoding='utf-8')
            planned, rows, _ = fuzz.batch_results(file)
        self.assertEqual(['a', 'b', 'c'], planned)
        self.assertEqual(['b'], [text for text in planned if text not in rows])

    def test_a_new_failure_fails(self):
        self.assertEqual(1, self.run_batch(['a'], [self.ran('a', 'NEW')])[0])

    def test_a_rejected_description_fails_unless_it_is_listed(self):
        refused = {'input': 'b', 'refused': 'no such value: t1.samples 65000'}
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), refused])
        self.assertEqual(1, code)
        self.assertIn('rejected: b: no such value', text)
        self.assertEqual(0, self.run_batch(['a', 'b\trefused'], [self.ran('a'), refused])[0])

    def test_the_checks_of_the_files_are_stated(self):
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), {**self.ran('b'), 'checks': {
            'read: demux': 1, 'read: seek anywhere': 1}, 'leftOut': ['damaged: the file is over 4 MB']}])
        self.assertEqual(0, code)
        self.assertIn('read: demux 2, read: seek anywhere 1', text)
        self.assertIn('left out: damaged: the file is over 4 MB 1', text)

    def test_a_reduced_run_is_no_full_one(self):
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), {**self.ran('b'), 'leftOut': ['read: way 2 of 2']}])
        self.assertEqual(1, code)
        self.assertIn('the run does not count: a reduced run: 1 inputs did not run read: way 2 of 2', text)
        silent = self.ran('a')
        del silent['leftOut']
        code, text = self.run_batch(['a'], [silent])
        self.assertEqual(1, code)
        self.assertIn('1 results do not say which checks of the files ran', text)

    def test_a_failure_before_any_rule_was_run(self):
        # one step that throws states no rule, and the planted bug may take it away
        thrown = {**self.ran('a', 'H7'), 'rules': 0, 'looked': 0}
        code, text = self.run_batch(['a'], [thrown])
        self.assertEqual(0, code)
        self.assertIn('planned 1, run 1, ', text)
        self.assertEqual(0, self.run_batch(['a'], [self.ran('a')], control=[thrown])[0])
        self.assertEqual(1, self.run_batch(['a'], [{**self.ran('a'), 'rules': 0, 'looked': 0}])[0])

    def test_a_file_that_a_tool_did_not_make_is_skipped(self):
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), {**self.ran('b', skips=['[input:not-built] ffmpeg']), 'rules': 0, 'looked': 0}])
        self.assertEqual(0, code)
        self.assertIn('run 1, skipped 1 (input:not-built 1)', text)

    def test_an_input_nothing_looked_at_did_not_run(self):
        # planted: it reached its end and stated rules, and none of them compared anything
        hollow = {**self.ran('b', skips=['[input:not-judged] no judge']), 'looked': 0}
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), hollow])
        self.assertEqual(0, code)
        self.assertIn('planned 2, run 1, skipped 1 (input:not-judged 1)', text)
        self.assertEqual(1, self.run_batch(['b'], [hollow])[0])
        code, text = self.run_batch(['a', 'b'], [self.ran('a'), {**hollow, 'skips': []}])
        self.assertEqual(1, code)
        self.assertIn('rejected: b: no rule looked at a result', text)

    def test_a_missing_tool_fails(self):
        rows = [self.ran('a'), self.ran('b', skips=['[oracle:ffmpeg] not on PATH'])]
        self.assertEqual(1, self.run_batch(['a', 'b'], rows)[0])
        self.assertEqual(0, self.run_batch(['a', 'b'], rows, '--may-miss', 'oracle:ffmpeg=1')[0])
        self.assertEqual(0, self.run_batch(['a', 'b'], rows, '--may-miss', 'b=oracle:ffmpeg')[0])
        for other in ('oracle:ffmpeg', 'oracle:ffmpeg=2', 'a=oracle:ffmpeg'):
            self.assertEqual(1, self.run_batch(['a', 'b'], rows, '--may-miss', other)[0], other)

    def test_a_result_after_a_failure_does_not_hide_it(self):
        code, text = self.run_batch(['a'], [self.ran('a', 'NEW'), self.ran('a')])
        self.assertEqual(1, code)
        self.assertIn('reported more than once: a', text)

    def test_a_control_that_says_nothing_fails(self):
        for before in ({'input': 'a', 'refused': 'no'}, self.ran('a', skips=['[oracle:ffmpeg] not on PATH']),
                       self.ran('a') | {'rules': 0, 'looked': 0}):
            code, _ = self.run_batch(['a'], [self.ran('a', 'NEW')], control=[before])
            self.assertNotIn(code, (0, None), before)

    def test_a_run_that_was_stopped_fails(self):
        code, text = self.run_batch(['a', 'b', 'c'], [self.ran('a')], code=1)
        self.assertEqual(1, code)
        self.assertIn('2 of 3 planned cases never ended', text)

    def test_an_empty_list_fails(self):
        self.assertEqual(1, self.run_batch(['# nothing'], [])[0])

    def test_a_planted_bug_that_fails_by_itself_is_no_catch(self):
        def rows(message):
            return {'a': {'failures': [{'message': message}]}}

        for message in ('PLANT FAILED ITSELF: x', 'after 3 packets: IllegalArgumentException: wrong number of arguments',
                        'timestamp -9223372036854774784 of track 1 is out of range'):
            self.assertEqual(['a'], fuzz.failed_plants({'a': ''}, rows(message), {}))
            self.assertEqual([], fuzz.failed_plants({'a': ''}, rows(message), rows(message)))
        self.assertEqual([], fuzz.failed_plants({'a': ''}, rows('IllegalStateException: planted'), {}))

    def test_a_planted_bug_that_changes_nothing_fails_unless_it_is_listed(self):
        rows, control = [self.ran('a', 'NEW'), self.ran('b')], [self.ran('a'), self.ran('b')]
        code, text = self.run_batch(['a', 'b'], rows, control=control)
        self.assertEqual(1, code)
        self.assertIn('planted, and nothing changed: b', text)
        self.assertEqual(1, self.run_batch(['b\tunchanged: it has no pictures'], rows[1:], control=control)[0])
        code, text = self.run_batch(['a', 'b\tunchanged: it has no pictures'], rows, control=control)
        self.assertEqual(0, code)
        self.assertIn('planted but unchanged 1 (1 listed)', text)

    def test_the_second_column_is_read_strictly(self):
        self.assertNotIn(self.run_batch(['a\tunchangd: typo'], [self.ran('a')])[0], (0, None))


class UnchangedTest(unittest.TestCase):
    """A run is compared with what the unchanged Smalt does, input by input."""

    ROW = {'steps': 3, 'rules': 5, 'looked': 9, 'skips': ['[input:no-judge] x'], 'compared': ['play\tx\tlength\tffmpeg', 'read\tx\tend\t'],
           'facts': {}, 'failures': [
               {'bug': 'H1', 'signature': 'play/length/x', 'message': '5 short\nmore'},
               {'bug': 'H1', 'signature': 'play/length/x', 'message': 'quite\tanother'},
               {'bug': 'H1', 'signature': 'play/length/x', 'message': '5 short'},
               {'bug': 'H2', 'signature': 'damaged/threads/x', 'message': 'X!'}]}

    def row(self, **changed):
        return {**copy.deepcopy(self.ROW), **changed}

    def kept(self, *rows, others=()):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / 'unchanged.tsv.gz'
            unchanged.write(file, {str(index): row for index, row in enumerate(rows)}, others)
            return unchanged.read(file)

    def kinds(self, before, now, others=()):
        """Returns the kinds of the findings, and whether the numbers were not compared."""
        findings, gone, loose = unchanged.compare(self.kept(before, others=others), {'0': now})
        return [change.kind for _, change in findings], [change.kind for _, change in gone], loose == ['0']

    def failures(self, *texts, signature='play/length/x', bug='H1'):
        """Returns the row with these messages instead of the first failures."""
        row = self.row()
        row['failures'] = [{'bug': bug, 'signature': signature, 'message': text} for text in texts] + row['failures'][3:]
        return row

    def test_a_run_against_itself(self):
        self.assertEqual(([], [], False), self.kinds(self.ROW, self.ROW))
        # in another order
        self.assertEqual(([], [], False), self.kinds(self.ROW, self.failures('5 short', '5 short', 'quite another')))

    def test_each_of_several_failures_counts(self):
        self.assertEqual((['OTHER'], [], False), self.kinds(self.ROW, self.failures('a new message', 'quite another', '5 short')))
        self.assertEqual((['OTHER'], [], False), self.kinds(self.ROW, self.failures('5 short', 'a new message', '5 short')))
        self.assertEqual((['OTHER'], [], False), self.kinds(self.ROW, self.failures('500 short', 'quite another', '5 short')))
        self.assertEqual((['HERE'], [], False), self.kinds(self.ROW, self.failures('5 short', 'quite another', '5 short', '5 short')))
        self.assertEqual(([], ['GONE'], False), self.kinds(self.ROW, self.failures('5 short', 'quite another')))

    def test_a_known_bug_in_an_input_that_did_not_have_it(self):
        clean = self.row(failures=[])
        self.assertEqual((['HERE'], [], False), self.kinds(clean, self.row(failures=self.ROW['failures'][:1])))
        self.assertEqual((['NEW'], [], False), self.kinds(self.ROW, self.row(failures=[
            *self.ROW['failures'], {'bug': 'NEW', 'signature': 'seek/length/x', 'message': '5 short'}])))

    def test_a_race_is_bound_to_the_inputs_that_had_it(self):
        clean = self.row(failures=self.ROW['failures'][:3])
        self.assertEqual((['HERE'], [], False), self.kinds(clean, self.ROW))
        self.assertEqual(([], [], False), self.kinds(clean, self.ROW, others=[{'0': self.ROW}]))
        self.assertEqual(([], [], False), self.kinds(self.ROW, clean))
        other = self.row()
        other['failures'][3]['message'] = '!X'
        self.assertEqual(([], [], False), self.kinds(self.ROW, other))

    def test_numbers_in_a_file_that_another_build_of_a_tool_made(self):
        before = self.row(facts={'made': '0123'})
        other = {**self.failures('500 short', 'quite another', '5 short'), 'facts': {'made': '4567'}}
        self.assertEqual(([], [], True), self.kinds(before, other))
        self.assertEqual((['OTHER'], [], False), self.kinds(before, {**other, 'facts': {'made': '0123'}}))
        self.assertEqual((['OTHER'], [], True), self.kinds(before, {**self.failures('5 long', 'quite another', '5 short'),
                                                                    'facts': {'made': '4567'}}))

    def test_a_check_that_does_not_run_any_more(self):
        self.assertEqual((['LOST'], [], False), self.kinds(self.ROW, self.row(looked=8)))
        self.assertEqual((['LOST'], [], False), self.kinds(self.ROW, self.row(rules=4)))
        self.assertEqual((['LOST'], [], False), self.kinds(self.ROW, self.row(compared=self.ROW['compared'][:1])))
        self.assertEqual((['LOST'], [], False), self.kinds(self.ROW, self.row(skips=['[input:no-judge] x', '[tool:y] gone'])))
        self.assertEqual(([], [], False), self.kinds(self.ROW, self.row(looked=10, rules=6, skips=[])))
        # the random seeks of another file meet a packet less
        self.assertEqual(([], [], True), self.kinds(self.ROW, self.row(looked=7, facts={'made': '1'})))
        self.assertEqual((['LOST'], [], True), self.kinds(self.ROW, self.row(looked=6, facts={'made': '1'})))

    def test_a_judge_that_is_gone_is_lost_and_one_more_is_not(self):
        one, two, none = ({'compared': ['play\tx\tthe length\t' + tools, 'read\tx\tend\t']} for tools in ('ffmpeg', 'ffmpeg+smalt-hmdec', ''))
        for less, more in ((none, one), (one, two), (none, two)):
            self.assertEqual(([], [], False), self.kinds(self.row(**less), self.row(**more)))
            self.assertEqual((['LOST'], [], False), self.kinds(self.row(**more), self.row(**less)))
        # another judge in its place
        other = {'compared': ['play\tx\tthe length\tMP4Box', 'read\tx\tend\t']}
        self.assertEqual((['LOST'], [], False), self.kinds(self.row(**one), self.row(**other)))

    def test_a_rule_that_runs_less_often_is_lost_though_another_runs_more(self):
        before = self.row(ran={'play\tx\tlength': 3, 'read\tx\tend': 2})
        self.assertEqual(([], [], False), self.kinds(before, before))
        self.assertEqual(([], [], False), self.kinds(before, self.row(ran={'play\tx\tlength': 4, 'read\tx\tend': 2, 'read\tx\tnew': 1})))
        self.assertEqual((['LOST'], [], False), self.kinds(before, self.row(ran={'play\tx\tlength': 2, 'read\tx\tend': 3})))
        self.assertEqual((['LOST'], [], False), self.kinds(before, self.row(ran={'play\tx\tlength': 3})))
        # the random seeks of another file
        self.assertEqual(([], [], True), self.kinds(before, self.row(ran={'play\tx\tlength': 1, 'read\tx\tend': 2}, facts={'made': '1'})))

    def test_a_new_excuse_is_a_finding(self):
        before = self.row(excused={'play\tx\tlength\ta-row': 2})
        self.assertEqual(([], [], False), self.kinds(before, before))
        self.assertEqual(([], [], False), self.kinds(before, self.ROW))
        self.assertEqual((['EXCUSED'], [], False), self.kinds(self.ROW, before))
        for more in ({'play\tx\tlength\ta-row': 3}, {'play\tx\tlength\ta-row': 2, 'play\tx\tlength\tb-row': 1},
                     {'play\tx\tlength\ta-row': 2, 'copy\tx\tlength\ta-row': 1}):
            self.assertEqual((['EXCUSED'], [], False), self.kinds(before, self.row(excused=more)))

    def test_a_place_in_the_file_is_no_other_message(self):
        late = 'seek to {} us: offset {} of a stream source was read after its parser released every byte below {}; 0.5 s'
        self.assertEqual(unchanged.says(late.format(5, 20, 1412), True), unchanged.says(late.format(5, 2000, 14), True))
        self.assertNotEqual(unchanged.says(late.format(5, 20, 1412), True), unchanged.says(late.format(6, 20, 1412), True))
        cost = '{}, more than the budget of {} (5 s and the index, {} % of the file)'
        self.assertEqual(unchanged.says(cost.format(4720001, 1333576, 96), True), unchanged.says(cost.format(4719959, 1333532, 96), True))
        self.assertNotEqual(unchanged.says(cost.format(4720001, 1333576, 96), True), unchanged.says(cost.format(4720001, 1333576, 97), True))
        self.assertNotEqual(unchanged.says('50, more than the budget of 40 (ms)', True), unchanged.says('51, more than the budget of 40 (ms)', True))
        self.assertNotEqual(unchanged.says('an offset 0.5 s', True), unchanged.says('an offset 0.7 s', True))
        self.assertNotEqual(unchanged.says('20 bytes are missing', True), unchanged.says('21 bytes are missing', True))

    def test_an_input_nobody_ran_before(self):
        findings, _, _ = unchanged.compare(self.kept(self.ROW), {'another': self.row(failures=[])})
        self.assertEqual(['NEW'], [change.kind for _, change in findings])

    def test_the_last_digits_of_a_measured_number_depend_on_the_processor(self):
        self.assertEqual(unchanged.says('by -2.9229572049527546 dB', True), unchanged.says('by -2.9229572244573623 dB', True))
        self.assertNotEqual(unchanged.says('by -2.92295 dB', True), unchanged.says('by -2.92296 dB', True))

    def test_the_committed_ones_against_themselves(self):
        before = unchanged.read(fuzz.EXPECTED)
        rows = {text: {'steps': one['counts'][0], 'rules': one['counts'][1], 'looked': one['counts'][2], 'skips': one['skips'],
                       'compared': one['compared'], 'ran': one['ran'], 'excused': one['excused'], 'facts': {'made': one['made']} if one['made'] else {}, 'failures': [
                           {'bug': bug, 'signature': signature, 'message': message} for bug, signature, message in one['failures']]}
                for text, one in before.items()}
        self.assertGreater(len(rows), 2000)
        self.assertEqual(([], [], []), unchanged.compare(before, rows))


class JobsTest(unittest.TestCase):
    """A list that several processes share."""

    def test_processes_beside_each_other_write_into_folders_of_their_own(self):
        lines, together = [], threading.Barrier(2)

        def start(line, **_):
            lines.append(next(word for word in line if word.startswith('-Dsmalt.test.fork=')))
            return mock.Mock(returncode=0, communicate=lambda timeout=None: (together.wait(10), None) and ('', None))

        with mock.patch.object(fuzz, 'start', start), mock.patch.object(fuzz, 'classpath', lambda module: []):
            with concurrent.futures.ThreadPoolExecutor(2) as pool:
                list(pool.map(lambda text: fuzz.structured_tool([text], '.'), 'ab'))
            self.assertEqual([f'-Dsmalt.test.fork=fork-{os.getpid()}00{n}' for n in (1, 2)], sorted(lines))
            with concurrent.futures.ThreadPoolExecutor(2) as pool:
                list(pool.map(lambda text: fuzz.structured_tool([text], '.'), 'cd'))
        self.assertEqual(2, len(set(lines)))

    def run_list(self, jobs, codes=(0, 0, 0)):
        with tempfile.TemporaryDirectory() as name:
            source, out = Path(name, 'a.lst'), Path(name, 'out.jsonl')
            source.write_text('# the list\na\n\nb\nc\nd\ne\n', encoding='utf-8')
            started = []

            def tool(arguments, *_):
                part = Path(arguments[1])
                started.append(part.name)
                lines = [line for line in part.read_text(encoding='utf-8').splitlines() if line and line[0] != '#']
                Path(arguments[2]).write_text(''.join(json.dumps({'input': line}) + '\n' for line in lines), encoding='utf-8')
                return mock.Mock(returncode=codes[int(part.stem.split('-')[1]) if '-' in part.stem else 0], stdout='')

            with mock.patch.object(fuzz, 'structured_tool', tool):
                result = fuzz.run_list(source, out, mock.Mock(jobs=jobs, planted=[], classes=[], time=1, may_miss=[]))
            return sorted(fuzz.batch_results(out)[1]), len(started), result.returncode

    def test_every_line_runs_once(self):
        for jobs, processes in ((1, 1), (2, 2), (3, 3), (9, 5)):
            self.assertEqual((['a', 'b', 'c', 'd', 'e'], processes, 0), self.run_list(jobs, (0,) * 9))

    def test_one_process_that_fails_fails_the_run(self):
        self.assertEqual(3, self.run_list(3, (0, 3, 0))[2])


class TableTest(unittest.TestCase):
    """The table of what the structured inputs compared (table.py)."""
    CONTAINERS = {'CAF': {'audio': ['OPUS', 'FLAC'], 'video': [], 'timed': False}}

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        for name in ('LIMITS', 'CELLS', 'REFUSALS'):
            file = self.directory / name
            file.write_text('', encoding='utf-8')
            patch = mock.patch.object(table, name, file)
            patch.start()
            self.addCleanup(patch.stop)
        table.save({('codec', 'FLAC in caf', 'sound alone', 'play', 'length'): 'own'}, smaller=True)
        # everything but the length of a sound that is played is a limit
        table.LIMITS.write_text('limit\t.*\t.*\t.*\t(?!play).*\t.*\tno rule\nlimit\t.*\t.*\t.*\tplay\t(?!length).*\tno player\n',
                                encoding='utf-8')

    def row(self, *compared, codec='FLAC', container='CAF', writer='smalt', seconds=1, damage='none'):
        return {'input': 'x', 'compared': ['\t'.join(line) for line in compared],
                'facts': {'container': container, 'tracks': [codec] if isinstance(codec, str) else codec,
                          'writer': writer, 'seconds': seconds, 'damage': damage}}

    def played(self, codec, tool='ffmpeg', **facts):
        return self.row(('play-sound', f'caf/{codec.lower()}', 'plain.length', tool), codec=codec, **facts)

    def full(self):
        return [self.played(codec, **facts) for codec in ('FLAC', 'OPUS') for facts in (
            {}, {'seconds': 20}, {'writer': 'ffmpeg'}, {'damage': 'cut'}, {'damage': 'flip'})]

    def problems(self, rows):
        return table.judge(rows, self.CONTAINERS)[1]

    def test_full_table_passes(self):
        self.assertEqual([], self.problems(self.full()))

    def test_empty_coarse_cell_without_a_reason_fails(self):
        rows = [row for row in self.full() if row['facts']['tracks'] != ['OPUS']]
        self.assertEqual(['nothing looks at any codec / OPUS / any / play / length, and LIMITS does not say why'],
                         self.problems(rows))

    def test_empty_fine_cell_is_only_counted(self):
        states, problems, _ = table.judge([row for row in self.full() if row['facts']['seconds'] < 12], self.CONTAINERS)
        self.assertEqual([], problems)
        self.assertEqual('empty', states['length', 'over 12 s', 'sound alone', 'play', 'length'])

    def test_own_word_needs_a_reason(self):
        rows = [self.row(('decode', f'caf/{codec.lower()}', 'length', ''), codec=codec) for codec in ('FLAC', 'OPUS')]
        self.assertIn('only Smalt itself judges any track / any / sound alone / play / length, and LIMITS does not say why',
                      self.problems(rows))
        table.LIMITS.write_text(table.LIMITS.read_text(encoding='utf-8') + 'enough=play:samples\t.*\t.*\t.*\tplay\tlength'
                                '\tcoded\n', encoding='utf-8')
        # not while no outside tool judges what it is compared with
        self.assertIn('only Smalt itself judges any track / any / sound alone / play / length, and LIMITS does not say why',
                      self.problems(rows))
        rows = [self.row(('decode', f'caf/{codec.lower()}', 'length', ''), ('play-sound', f'caf/{codec.lower()}',
                'plain.samples', 'ffmpeg'), codec=codec) for codec in ('FLAC', 'OPUS')]
        self.assertEqual([], self.problems(rows))
        # it is no reason for a cell that nothing filled
        self.assertIn('nothing looks at any codec / OPUS / any / play / length, and LIMITS does not say why',
                      self.problems(rows[:1]))

    def test_own_word_without_an_outside_link_is_no_row(self):
        table.LIMITS.write_text('enough\t.*\t.*\t.*\tplay\tlength\tcoded\n', encoding='utf-8')
        with self.assertRaises(SystemExit):
            table.limits()

    def test_pairs_need_samples_only_where_they_are_played_sought_and_copied(self):
        cells = table.together({('codec', 'FLAC in caf', 'sound alone', operation, 'samples'): {'ffmpeg': 1}
                                for operation in ('play', 'edit')})
        self.assertEqual([('pair', 'FLAC in caf', 'any', 'play', 'samples')], [cell for cell in cells if cell[0] == 'pair'])

    def test_every_mark_is_counted_as_what_it_is(self):
        states = {('pair', str(number), 'any', 'play', 'samples'): mark for number, mark in enumerate(
            ('ffmpeg', 'enough', 'check', 'none', 'limit', 'own', 'empty'))}
        self.assertEqual(['Cells that have to be judged: 7. Judged 3 (1 by an outside tool, 1 where the word of Smalt is '
                          'enough, 1 by another check), only by Smalt itself 1, listed limit 1, empty 1; does not apply 1.'],
                         [line for line in table.page(states, {}).splitlines() if line.startswith('Cells')])

    def test_filled_cell_that_becomes_empty_fails_although_a_limit_fits(self):
        table.save(table.judge(self.full(), self.CONTAINERS)[0])
        table.LIMITS.write_text('limit\t.*\t.*\t.*\t.*\t.*\tanything\n', encoding='utf-8')
        problems = self.problems([row for row in self.full() if row['facts']['tracks'] != ['OPUS']])
        self.assertEqual(['any codec / OPUS / any / play / length: was compared by ffmpeg, now limit',
                          'codec / OPUS in caf / sound alone / play / length: was compared by ffmpeg, now limit'], problems)

    def test_missing_or_shortened_baseline_fails(self):
        table.save(table.judge(self.full(), self.CONTAINERS)[0])
        text = table.CELLS.read_text(encoding='utf-8')
        self.assertEqual([], self.problems(self.full()))
        table.CELLS.unlink()
        self.assertEqual(['CELLS is missing: nothing says what a run has to compare'], self.problems(self.full()))
        with self.assertRaisesRegex(SystemExit, 'nothing tells what would be lost'):
            table.save(table.judge(self.full(), self.CONTAINERS)[0])
        self.assertFalse(table.CELLS.exists())
        for left in (lambda line: not line.startswith('codec\t'), lambda line: line.startswith('#'), lambda line: not
                     line.startswith('# holds')):
            table.CELLS.write_text(''.join(f'{line}\n' for line in text.splitlines() if left(line)), encoding='utf-8')
            self.assertIn('CELLS does not hold what it says', self.problems(self.full())[0])
        table.CELLS.write_text(text.replace('=ffmpeg', '=own', 1), encoding='utf-8')
        self.assertIn('CELLS does not hold what it says', self.problems(self.full())[0])

    def test_smaller_table_is_saved_only_when_asked(self):
        table.save(table.judge(self.full(), self.CONTAINERS)[0])
        text = table.CELLS.read_text(encoding='utf-8')
        fewer = table.judge([row for row in self.full() if row['facts']['tracks'] != ['OPUS']], self.CONTAINERS)[0]
        with self.assertRaisesRegex(SystemExit, 'OPUS in caf / sound alone / play / length: was compared by ffmpeg, now empty'):
            table.save(fewer)
        self.assertEqual(text, table.CELLS.read_text(encoding='utf-8'))
        self.assertIn('any codec / OPUS / any / play / length: was compared by ffmpeg, now empty', table.save(fewer, True))
        self.assertNotIn('OPUS', table.CELLS.read_text(encoding='utf-8'))

    def test_judge_that_did_not_answer_fills_nothing(self):
        rows = self.full() + [self.played('OPUS')]
        table.save(table.judge(rows, self.CONTAINERS)[0])
        for row in rows:
            row['compared'] = [line.replace('ffmpeg', 'ffprobe') for line in row['compared']]
        self.assertIn('length / over 12 s / sound alone / play / length: was compared by ffmpeg, now empty',
                      self.problems(rows))

    def test_unknown_rule_fails(self):
        self.assertEqual(['no line of structured-table.tsv fits the rule plain.new of the step play-new'], self.problems(
            self.full() + [self.row(('play-new', 'caf/flac', 'plain.new', ''))]))

    def test_refusal_that_no_document_names_fails(self):
        rows = self.full() + [self.row(('refused', 'caf/flac', 'seek by Demuxer.isSeekable', ''))]
        self.assertEqual(['caf/flac: Smalt refuses seek by Demuxer.isSeekable, which the documentation does not say'],
                         self.problems(rows))
        table.REFUSALS.write_text('caf/[!p]*\tseek by Demuxer.isSeekable\twhere\n', encoding='utf-8')
        self.assertEqual([], self.problems(rows))
        rows += [self.row(('refused', 'caf/pcm_s16le', 'seek by Demuxer.isSeekable', ''))]
        self.assertEqual(['caf/pcm_s16le: Smalt refuses seek by Demuxer.isSeekable, which the documentation does not say'],
                         self.problems(rows))

    def test_limit_that_is_filled_fails(self):
        table.LIMITS.write_text(table.LIMITS.read_text(encoding='utf-8') + 'limit\tcodec\tFLAC in caf\t.*\tplay\tlength\told\n',
                                encoding='utf-8')
        self.assertEqual(['LIMITS: no cell needs this row: old'], self.problems(self.full()))

    def test_tracks_that_a_rule_did_not_look_at_stay_empty(self):
        row = self.row(('play-sound', 'mp4/opus+flac+h264', 'plain.length', 'ffmpeg'), codec=['OPUS', 'FLAC', 'H264'],
                       container='MP4')
        self.assertEqual({'sound beside pictures'}, {cell[2] for cell in table.fill([row])[0]})

    def test_offset_needs_both_kinds(self):
        for codec, wanted in (['FLAC'], False), (['H264', 'FLAC'], True):
            row = self.row(('reader', 'mp4/flac', 'pts', 'ffprobe'), codec=codec, container='MP4')
            self.assertEqual(wanted, 'offset' in {cell[4] for cell in table.fill([row])[0]})

    def test_copy_counts_for_both_containers_and_only_the_first_for_the_writer(self):
        row = self.row(('remux-to-mp4', 'caf/flac', 'sound-length', ''), ('seek-sound', 'mp4/flac', 'file.first', ''),
                       writer='ffmpeg')
        writers = {cell[1:2] + cell[3:4] for cell in table.fill([row])[0] if cell[0] == 'writer'}
        self.assertEqual({('caf by ffmpeg', 'copy from'), ('mp4 by smalt', 'copy into'), ('mp4 by smalt', 'seek')}, writers)

    def test_saved_cells_come_back(self):
        states = table.judge(self.full(), self.CONTAINERS)[0]
        table.save(states)
        self.assertEqual({cell: name for cell, name in states.items() if name not in ('empty', 'limit')}, table.saved()[0])


if __name__ == '__main__':
    unittest.main()

#!/usr/bin/env python3
"""Tests of pipeline.py: the plan, and the way of the corpus and of the results from one run to the next."""
import contextlib
import hashlib
import io
import json
import math
import random
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import fuzz
import pipeline

MP4, OGG, ICC = 'core:DemuxerFuzzTest.mp4', 'core:DemuxerFuzzTest.ogg', 'core:ColorFuzzTest.icc'
COLUMNS = ['target', 'max_len', 'result'] + fuzz.MEASURES


def report(*rows):
    lines = ['\t'.join(COLUMNS)]
    for name, result, fuzzing in rows:
        lines.append('\t'.join([name, '9', result] + ['10.0', '20.0', '30.0', str(fuzzing)] + ['1'] * 8))
    return '\n'.join(lines) + '\n'


class PlanTest(unittest.TestCase):
    def test_every_target_is_planned_once_within_the_limit(self):
        targets = [target.name for target in fuzz.discover()]
        times = pipeline.read_times([pipeline.TIMES_FILE])
        for jobs, limit in ((1, 270), (2, 270), (2, 330), (4, 200)):
            with self.subTest(jobs=jobs, limit=limit):
                planned = pipeline.plan(targets, times, 1800, jobs, limit)
                names = [name for shard in planned['shards'] for name in shard['targets']]
                self.assertEqual(sorted(targets), sorted(names))
                minutes = [shard['minutes'] for shard in planned['shards']]
                self.assertLessEqual(max(minutes), limit)
                # a target takes about half an hour, so balance cannot be finer
                self.assertLessEqual(max(minutes) - min(minutes), 45)

    def test_no_machine_more_than_needed(self):
        targets = [target.name for target in fuzz.discover()]
        times = pipeline.read_times([pipeline.TIMES_FILE])
        planned = pipeline.plan(targets, times, 1800, 2, 270)
        work = sum(pipeline.seconds(name, times, 1800) for name in targets) / 3600
        room = (270 - pipeline.OVERHEAD_MINUTES) / 60 * 2
        self.assertLessEqual(len(planned['shards']), work / room + 2)

    def test_a_slow_target_moves_the_plan(self):
        targets = [target.name for target in fuzz.discover()]
        slow = {MP4: {'startup': 60, 'replay': 1800, 'prune': 3600}}
        planned = pipeline.plan(targets, slow, 1800, 2, 270)
        shard = next(shard for shard in planned['shards'] if MP4 in shard['targets'])
        self.assertEqual(MP4, shard['targets'][0])
        with self.assertRaises(SystemExit):
            pipeline.plan(targets, {MP4: {'startup': 60, 'replay': 9000, 'prune': 9000}}, 1800, 2, 270)

    def test_the_times_name_targets(self):
        self.assertEqual(set(), set(pipeline.read_times([pipeline.TIMES_FILE]))
                         - {target.name for target in fuzz.discover()})


class CorpusTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.slugs = {target.name: target.slug for target in fuzz.discover()}
        self.plan = self.root / 'plan.json'
        self.plan.write_text(json.dumps({'time': 1800, 'jobs': 2, 'shards': [
            {'name': '01', 'targets': [MP4]}, {'name': '02', 'targets': [OGG]}, {'name': '03', 'targets': [ICC]}]}))
        output = contextlib.redirect_stdout(io.StringIO())
        output.__enter__()
        self.addCleanup(output.__exit__, None, None, None)

    def corpus(self, directory, inputs, times=None):
        """Writes the corpus a run leaves, from the inputs of each target."""
        staging = self.root / 'make'
        for name, values in inputs.items():
            for value in values:
                path = staging / self.slugs.get(name, name) / hashlib.sha1(value).hexdigest()
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(value)
        (self.root / directory).mkdir(parents=True, exist_ok=True)
        staging.mkdir(exist_ok=True)
        pipeline.pack(staging, self.root / directory / 'corpus.tar.gz')
        pipeline.shutil.rmtree(staging)
        if times:
            (self.root / directory / 'times.tsv').write_text(times)
        return self.root / directory

    def read(self, directory):
        found = {}
        with pipeline.tarfile.open(self.root / directory / 'corpus.tar.gz') as tar:
            for member in tar:
                found.setdefault(member.name.split('/')[0], set()).add(tar.extractfile(member).read())
        return {name: found.get(slug, set()) for name, slug in self.slugs.items() if slug in found}

    def shard(self, name, target, inputs, pruned, result='ok', fuzzing=1801):
        directory = self.corpus(f'shards/{name}', {target: inputs})
        (directory / 'report.tsv').write_text(report((target, result, fuzzing)))
        results = directory / 'results' / self.slugs[target]
        results.mkdir(parents=True)
        (results / ('pruned' if pruned else 'fuzz.log')).write_text('')

    def test_a_pruned_corpus_replaces_and_the_others_keep_what_there_was(self):
        previous = self.corpus('previous', {MP4: [b'old', b'both'], OGG: [b'old'], ICC: [b'lost?'], 'smalt_gone': [b'x']},
                               'target\tstartup\treplay\tprune\n' + ICC + '\t1\t2\t3\n')
        self.shard('fuzz-shard-01', MP4, [b'both', b'new'], pruned=True)
        self.shard('fuzz-shard-02', OGG, [b'old', b'found'], pruned=False)
        # the machine of the third shard died and left nothing
        pipeline.merge(previous, self.root / 'shards', self.plan, self.root / 'out')
        self.assertEqual({MP4: {b'both', b'new'}, OGG: {b'old', b'found'}, ICC: {b'lost?'}}, self.read('out'))
        times = pipeline.read_times([self.root / 'out' / 'times.tsv'])
        self.assertEqual({'startup': 10, 'replay': 20, 'prune': 30}, times[MP4])
        self.assertEqual({'startup': 1, 'replay': 2, 'prune': 3}, times[ICC])

    def interleave(self, steps, pruned=True):
        """Plays runs that share the artifacts of a repository. Each name in steps is the next step of that run: it takes
        the corpus, fuzzes and prunes, or uploads. Returns what a run after all of them starts from."""
        artifacts, begun, folder = {}, {}, tempfile.mkdtemp(dir=self.root)
        targets = {target.name: target for target in fuzz.discover() if target.name in (MP4, OGG, ICC)}
        self.enterContext(mock.patch.object(pipeline, 'by_name', lambda: targets))

        def fetch(out):
            with mock.patch.object(pipeline, 'left_behind', lambda: [(str(number), 'run') for number in
                                                                     sorted(artifacts, reverse=True)]), \
                    mock.patch.object(pipeline, 'download', lambda artifact: artifacts[int(artifact)]):
                pipeline.fetch(self.root / folder / out)
        for name in steps:
            begun[name] = begun.get(name, 0) + 1
            root = self.root / folder / name
            if begun[name] == 1:
                fetch(name + '/start')
            elif begun[name] == 2:
                have = self.read(root / 'start').get(MP4, set())
                self.shard('fuzz-shard-01', MP4, sorted(have | {name.encode()}), pruned=pruned)
                (self.root / 'shards').rename(root / 'shards')
                pipeline.merge(root / 'start', root / 'shards', self.plan, root / 'out')
            else:
                artifacts[len(artifacts) + 1] = {file.name: file.read_bytes() for file in (root / 'out').iterdir()}
        fetch('last')
        return self.read(f'{folder}/last')[MP4]

    def test_two_runs_at_the_same_time_lose_nothing(self):
        # both take the corpus before either leaves one, and either may end first
        for steps in ('aabbab', 'abababba'[:6], 'abbaab', 'abbbaa', 'aaabbb'):
            with self.subTest(steps=steps):
                self.assertEqual({b'a', b'b'}, self.interleave(steps))

    def test_no_order_of_runs_loses_an_input(self):
        chance = random.Random(7)
        for _ in range(40):
            steps = list('abcde' * 3)
            chance.shuffle(steps)
            with self.subTest(steps=steps):
                self.assertEqual({name.encode() for name in 'abcde'}, self.interleave(steps, chance.random() < 0.5))

    def test_a_corpus_that_is_part_of_another_is_not_taken_again(self):
        artifacts = {'1': 'made-from', '2': 'made-from 1', '3': 'made-from 1'}
        taken = []

        def download(artifact):
            taken.append(artifact)
            made = self.corpus('one', {MP4: [artifact.encode()]}, 'target\n') / 'corpus.tar.gz'
            return {'corpus.tar.gz': made.read_bytes(), 'times.tsv': b'target\n',
                    'made-from.txt': '\n'.join(artifacts[artifact].split()[1:]).encode()}
        with mock.patch.object(pipeline, 'left_behind', lambda: [('3', 'c'), ('2', 'b'), ('1', 'a')]), \
                mock.patch.object(pipeline, 'download', download):
            pipeline.fetch(self.root / 'start')
        self.assertEqual(['3', '2'], taken)
        self.assertEqual({b'2', b'3'}, self.read('start')[MP4])
        self.assertEqual('1\n2\n3\n', (self.root / 'start' / 'made-from.txt').read_text())

    def test_only_corpora_of_the_default_branch_are_taken(self):
        listed = '\n'.join('\t'.join(row) for row in [
            ['2026-01-01', '1', '10', 'fuzz-corpus-1', 'master'], ['2026-01-03', '3', '12', 'fuzz-corpus-2', 'master'],
            ['2026-01-02', '2', '11', 'fuzz-corpus-1', 'other'], ['2026-01-04', '4', '13', 'fuzz-start', 'master'],
            ['2026-01-05', '5', '14', 'fuzz-corpus-x', 'master']])
        with mock.patch.object(pipeline.subprocess, 'run', lambda *_, **__: mock.Mock(stdout=listed)), \
                mock.patch.dict(pipeline.os.environ, {'GITHUB_REPOSITORY': 'a/b', 'DEFAULT_BRANCH': 'master'}):
            self.assertEqual([('3', '12'), ('1', '10')], pipeline.left_behind())

    def test_a_download_that_fails_ends_the_run(self):
        def fail(_):
            raise pipeline.subprocess.CalledProcessError(1, 'gh')
        with mock.patch.object(pipeline, 'left_behind', lambda: [('1', 'a')]), \
                mock.patch.object(pipeline, 'download', fail), \
                self.assertRaises(pipeline.subprocess.CalledProcessError):
            pipeline.fetch(self.root / 'start')

    def test_the_coverage_of_a_clean_target_is_kept(self):
        previous = self.corpus('previous', {}, f'target\tstartup\treplay\tprune\tcov\n{MP4}\t1\t2\t3\t90\n{OGG}\t1\t2\t3\t80\n')
        self.shard('fuzz-shard-01', MP4, [b'a'], pruned=True)
        self.shard('fuzz-shard-02', OGG, [b'a'], pruned=True, result='the coverage stayed at 1, usual is 80')
        pipeline.merge(previous, self.root / 'shards', self.plan, self.root / 'out')
        self.assertEqual({MP4: 1, OGG: 80}, fuzz.usual_coverage(self.root / 'out' / 'times.tsv'))

    def test_the_first_run_has_no_corpus(self):
        self.shard('fuzz-shard-01', MP4, [b'new'], pruned=True)
        (self.root / 'start').mkdir()
        pipeline.merge(self.root / 'start', self.root / 'shards', self.plan, self.root / 'out')
        self.assertEqual({MP4: {b'new'}}, self.read('out'))

    def test_a_shard_gets_and_gives_back_its_own_targets(self):
        corpus = self.corpus('previous', {MP4: [b'mine', b'x' * (2 << 20)], OGG: [b'not mine']})
        with mock.patch.object(fuzz, 'WORK', self.root / 'work'):
            fuzz.WORK.mkdir()
            pipeline.unpack(corpus, self.plan, '01')
            target = pipeline.by_name()[MP4]
            # an input beyond the limit of its target would only be cut short
            self.assertEqual([b'mine'], [path.read_bytes() for path in (target.work / 'corpus').iterdir()])
            self.assertFalse(pipeline.by_name()[OGG].work.exists())
            self.assertEqual([MP4], [t.name for t in fuzz.select(fuzz.discover(), f'@{fuzz.WORK / "shard.txt"}')])
            (target.work / 'corpus' / 'added').write_bytes(b'added')
            (target.work / 'findings').mkdir()
            (target.work / 'findings' / 'crash-1').write_bytes(b'bad')
            (target.work / 'fuzz.log').write_text('== Java Exception: java.lang.AssertionError: bad\n')
            (fuzz.WORK / 'report.tsv').write_text(report((MP4, '1 findings (exit 77)', 1801)))
            pipeline.collect(self.plan, '01', self.root / 'shards' / 'fuzz-shard-01')
        self.assertEqual([(MP4, 'java.lang.AssertionError: bad', '', 'crash-1')], fuzz.collect([self.root / 'shards']))
        pipeline.merge(corpus, self.root / 'shards', self.plan, self.root / 'out')
        self.assertEqual({b'mine', b'added'}, self.read('out')[MP4] - {b'x' * (2 << 20)})

    def verified(self, everything=(MP4, OGG, ICC)):
        targets = {name: None for name in everything}
        with mock.patch.object(pipeline, 'by_name', lambda: targets):
            return pipeline.verify(self.plan, self.root / 'shards')

    def test_a_clean_run(self):
        for name, target in (('01', MP4), ('02', OGG), ('03', ICC)):
            self.shard(f'fuzz-shard-{name}', target, [b'a'], pruned=True)
        lines, clean = self.verified()
        self.assertTrue(clean)
        self.assertIn('3 of 3 targets clean', lines[0])
        # a target that was added and not planned
        self.assertFalse(self.verified((MP4, OGG, ICC, 'core:NewFuzzTest.new'))[1])
        # unless some were selected by hand, which the page says
        planned = json.loads(self.plan.read_text(encoding='utf-8'))
        self.plan.write_text(json.dumps(planned | {'selected': True}), encoding='utf-8')
        lines, clean = self.verified((MP4, OGG, ICC, 'core:NewFuzzTest.new'))
        self.assertTrue(clean)
        self.assertIn('A trial of 3 of the 4 targets.', lines)

    def test_a_finding_a_dead_machine_and_a_short_run_fail(self):
        self.shard('fuzz-shard-01', MP4, [b'a'], pruned=True, result='2 findings (exit 77)')
        self.shard('fuzz-shard-02', OGG, [b'a'], pruned=True, fuzzing=1700)
        lines, clean = self.verified()
        self.assertFalse(clean)
        page = '\n'.join(lines)
        self.assertIn('0 of 3 targets clean', page)
        self.assertIn(f'| `{MP4}` | 2 findings (exit 77) |', page)
        self.assertIn(f'| `{OGG}` | fuzzed for 1700 of 1800 s |', page)
        self.assertIn(f'| `{ICC}` | not fuzzed: its machine failed or was canceled |', page)

    def test_a_time_that_is_no_number_fails(self):
        for name, target, time in (('01', MP4, math.nan), ('02', OGG, math.inf), ('03', ICC, 1800)):
            self.shard(f'fuzz-shard-{name}', target, [b'a'], pruned=True, fuzzing=time)
        lines, clean = self.verified()
        self.assertFalse(clean)
        self.assertIn('1 of 3 targets clean', lines[0])

    def test_a_plan_without_a_target_or_a_time_fails(self):
        for planned in ({'time': 1800, 'shards': []}, {'time': 1800, 'shards': [{'name': '01', 'targets': []}]},
                        {'time': 0, 'shards': [{'name': '01', 'targets': [MP4]}]},
                        {'time': math.nan, 'shards': [{'name': '01', 'targets': [MP4]}]}):
            with self.subTest(planned=planned):
                self.plan.write_text(json.dumps(planned | {'selected': True}), encoding='utf-8')
                self.assertFalse(self.verified()[1])
        with self.assertRaises(SystemExit):
            pipeline.plan([], {}, 1800, 2, 270)
        with self.assertRaises(SystemExit):
            pipeline.plan([MP4], {}, 0, 2, 270)


if __name__ == '__main__':
    unittest.main()

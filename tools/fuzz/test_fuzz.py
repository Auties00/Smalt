#!/usr/bin/env python3
"""Tests of the summary command of fuzz.py, over directories laid out as ClusterFuzzLite and "budget" leave them."""
import contextlib
import hashlib
import io
import os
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


if __name__ == '__main__':
    unittest.main()

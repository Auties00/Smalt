#!/usr/bin/env python3
"""Runs Smalt's coverage-guided fuzz targets (Jazzer @FuzzTest methods) outside the normal build.

The targets are the @FuzzTest methods of the */src/test/java/**/fuzz/*FuzzTest.java classes of the codec
modules. A normal Maven build replays their seeds and saved findings as plain tests; this script fuzzes them
with Jazzer's standalone driver on the test class path of their module (see README.md next to it).

Commands:
  list [--select SPEC]                 prints the targets, as module:Class.method
  build [--online]                     compiles the fuzzed modules and records their test class paths
  seeds [--select SPEC]                gathers extra seeds from the vectors of the hosted test data
                                       (SMALT_TESTDATA, when pulled) into target/fuzz/<target>/seeds
  vectors --out DIR [--select SPEC]    copies the hosted vectors the seeds are made from into DIR/vectors, so that a
                                       build elsewhere can use DIR as its SMALT_TESTDATA without pulling everything
  run TARGET [--time S] [--no-build]   fuzzes one target; findings land in target/fuzz/<target>/findings
  budget [--time S] [--select SPEC]    fuzzes every selected target and prints a summary; exits with 1 when a target
                                       found something, tried no new input or did not finish. S counts from the end
                                       of the replay of the corpus; --report FILE writes the measurements of a run
  reproduce TARGET FILE...             runs inputs once through a target and prints what they throw
  save TARGET FILE [--name NAME]       copies a (minimized) finding to the module's fuzz-regressions, where
                                       every build replays it
  minimize TARGET FILE                 shrinks a crashing input with libFuzzer's -minimize_crash
  describe FILE                        runs the text of a structured input once and prints the rules that do not hold
  batch LIST [--time S] [--out FILE]   runs a list of descriptions, one a line with | between its fields, and states how
                                       many were planned, ran, were skipped or rejected, or never ended; exits with 1
                                       when these do not add up, on a new failure, on a missing tool (but for
                                       --may-miss CASE=REASON or REASON=NUMBER) and on a rejected one, unless "refused" stands behind it after
                                       a tab. --planted DIR puts classes with a planted bug first, and --control FILE is
                                       the --out of the same list without it: a line that gives the same with the bug
                                       fails, unless "unchanged: <why>" stands behind it. --classes DIR puts classes
                                       compiled elsewhere first
  summary DIR... [--unsaved]           names the findings under directories of a fuzzing run (target, exception,
                                       input) as a table, and in a GitHub workflow also on the page of the run;
                                       --unsaved leaves out the inputs saved under fuzz-regressions
  package --out DIR [--select SPEC]    lays the targets out for ClusterFuzzLite: a JDK, the class paths, one
                                       launcher per target, seed corpus zips and dictionaries

SPEC is a comma-separated list of modules, module:Class, module:Class.method or shard=K/N (every Nth
byte target, starting at the Kth); a file name starting with @ reads the list from that file. The structured
targets are those of the module it; without SPEC, only run and budget take them, since they need the outside tools. Maven and the JDK
come from PATH and JAVA_HOME (Java 26).
"""
import argparse
import collections
import concurrent.futures
import csv
import gzip
import hashlib
import itertools
import json
import math
import os
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import threading
import time
import zipfile
from pathlib import Path

import table

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'harness'))
from counts import DOES_NOT_APPLY, Counts, environment  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(os.environ['SMALT_FUZZ_WORK']).resolve() if os.environ.get('SMALT_FUZZ_WORK') else ROOT / 'target' / 'fuzz'
MODULES = ['core', 'image', 'audio', 'video', 'mpeg', 'capture', 'desktop', 'it']
# The module of the structured targets, whose inputs are descriptions of files that outside tools help to build and judge.
STRUCTURED = 'it'
CLASSPATH_FILE = 'fuzz.classpath'
DRIVER = 'com.code_intelligence.jazzer.Jazzer'
JVM_FLAGS = ['-XX:+EnableDynamicAgentLoading', '--add-modules', 'jdk.incubator.vector',
             '--enable-native-access=ALL-UNNAMED', '-XX:+UseSerialGC']
INSTRUMENT = '--instrumentation_includes=com.github.auties00.smalt.**'
# FUZZ-TAG separates the packets of a FuzzPackets input, FUZZ-ALP the color and alpha frames of a packet.
MARKER_DICTIONARY = '"FUZZ-TAG"\n"FUZZ-ALP"\n'
# libFuzzer's artifact prefixes; a slow-unit- artifact records an input slower than -report_slow_units, which is
# reported but is not a finding.
FINDING_PREFIXES = ('crash-', 'timeout-', 'oom-', 'leak-')
# The seconds one input may take before it is a finding, as on OSS-Fuzz and ClusterFuzzLite.
DEFAULT_TIMEOUT = 25
# The same for a structured input: it runs a program of operations, and outside tools answer about some of them.
STRUCTURED_TIMEOUT = 120
STRUCTURED_TOOL = 'com.github.auties00.smalt.harness.structured.StructuredTool'
# The seconds the findings of a structured target may be shrunken for after its fuzzing, together, and the most for one.
SHRINK_TOTAL = 600
SHRINK_SECONDS = 120
# The largest input of each target and its reason; also the bound of its seeds.
TARGETS_FILE = Path(__file__).resolve().parent / 'targets.tsv'
# The documented exceptions and the differences the targets accept (testkit FuzzDifferences).
DIFFERENCES_FILE = ROOT / 'core' / 'src' / 'test' / 'resources' / 'fuzz-differences.tsv'
# The extra seeds of a target, spread evenly over the sizes of the vectors that fit it: every run replays them all.
MAX_EXTRA_SEEDS = 48
# The largest container file that is converted to packet seeds, whose tracks are cut to the limits below.
MAX_CONVERTED_FILE = 4 * 1024 * 1024
# The caps of a packet seed converted from a container track. A few packets reach most of a decoder; the byte cap
# leaves room under the limits of targets.tsv for the fuzzer to add to a seed.
CONVERTED_MAX_BYTES = 192 * 1024
CONVERTED_MAX_PACKETS = 32
# The seconds the replay of a corpus may take before the run of a target is given up and fails, and the seconds a
# process may go on after it was told to stop, beyond the timeout of the input it is running.
MAX_REPLAY_SECONDS = 1800
STOP_GRACE_SECONDS = 60
# The hosted vectors each input target starts from, by file extension.
SEED_EXTENSIONS = {
    'image:ImageFuzzTest.jpeg': ['.jpg', '.jpeg'],
    'image:ImageFuzzTest.png': ['.png', '.apng'],
    'image:ImageFuzzTest.gif': ['.gif'],
    'image:ImageFuzzTest.webp': ['.webp'],
    'image:ImageFuzzTest.bmp': ['.bmp'],
    'image:ImageFuzzTest.tiff': ['.tif', '.tiff'],
    'image:ImageFuzzTest.ico': ['.ico', '.cur'],
    'image:ImageFuzzTest.jxl': ['.jxl'],
    'image:ImageFuzzTest.jxlFloat': ['.jxl'],
    'image:ImageFuzzTest.jxlJpeg': ['.jxl'],
    'image:ImageMetadataFuzzTest.webpContainer': ['.webp'],
    'image:ImageMetadataFuzzTest.metadata': ['.jpg', '.png', '.webp', '.tif', '.gif', '.heic', '.avif'],
    'image:ImageMetadataFuzzTest.jpegTransform': ['.jpg', '.jpeg'],
    'video:VideoFuzzTest.avif': ['.avif'],
    'mpeg:MpegFuzzTest.heic': ['.heic', '.heif'],
    'mpeg:MpegFuzzTest.h264Info': ['.h264', '.264', '.jsv', '.avc', '.26l'],
    'core:RemuxFuzzTest.mp4': ['.mp4', '.mov', '.m4a', '.3gp', '.mkv', '.webm', '.ts', '.ogg', '.opus'],
    'core:ColorFuzzTest.icc': ['.icc', '.icm'],
    'core:ProbeFuzzTest.probe': ['.mp4', '.mkv', '.webm', '.ogg', '.flac', '.mov', '.3gp', '.jpg', '.png', '.webp',
                                 '.tif', '.jxl', '.avif', '.heic'],
    'core:TagFuzzTest.tags': ['.mp3', '.flac', '.ogg', '.opus', '.m4a', '.mp4'],
    'core:DemuxerFuzzTest.mp4': ['.mp4', '.mov', '.m4a', '.3gp', '.m4v'],
    'core:DemuxerFuzzTest.matroska': ['.mkv', '.webm', '.mka'],
    'core:DemuxerFuzzTest.ogg': ['.ogg', '.opus', '.oga', '.ogv'],
    'core:DemuxerFuzzTest.mpegAudio': ['.mp3'],
    'core:DemuxerFuzzTest.adts': ['.aac', '.adts'],
    'core:DemuxerFuzzTest.wav': ['.wav'],
    'core:DemuxerFuzzTest.flac': ['.flac'],
    'core:DemuxerFuzzTest.amr': ['.amr', '.awb'],
    'core:DemuxerFuzzTest.aiff': ['.aif', '.aiff', '.aifc'],
    'core:DemuxerFuzzTest.caf': ['.caf'],
    'core:DemuxerFuzzTest.mpegTs': ['.ts', '.m2ts', '.mts'],
    'core:DemuxerFuzzTest.subRip': ['.srt'],
    'core:DemuxerFuzzTest.webVtt': ['.vtt'],
    'core:SubtitleFuzzTest.read': ['.srt', '.vtt', '.mkv'],
    'core:DemuxerFuzzTest.oggStream': ['.ogg', '.opus', '.oga', '.ogv'],
    'core:DemuxerFuzzTest.mpegTsAllPrograms': ['.ts', '.m2ts', '.mts'],
    'core:FontFuzzTest.font': ['.otf', '.ttf'],
    'core:RemuxFuzzTest.tags': ['.mp4', '.mov', '.m4a', '.3gp', '.mkv', '.webm', '.ts', '.ogg', '.opus'],
    'core:TranscodeFuzzTest.concat': ['.wav'],
    'core:TranscodeFuzzTest.combine': ['.wav'],
    'core:TranscodeFuzzTest.effects': ['.wav'],
    'image:ImageFuzzTest.jpegHdr': ['.jpg', '.jpeg'],
    'image:ImageFuzzTest.jpegGainMap': ['.jpg', '.jpeg'],
    'image:ImageFuzzTest.jxlFeatures': ['.jxl'],
    'image:ImageFuzzTest.jxlRecompress': ['.jpg', '.jpeg'],
    'image:ImageFuzzTest.tiffTags': ['.tif', '.tiff'],
    'video:VideoFuzzTest.avifGainMap': ['.avif'],
    'mpeg:MpegFuzzTest.heicGainMap': ['.heic', '.heif'],
    'desktop:DesktopFuzzTest.imageio': ['.jpg', '.png', '.gif', '.webp', '.tif', '.bmp', '.ico', '.jxl'],
    'desktop:DesktopFuzzTest.sound': ['.mp3', '.flac', '.ogg', '.opus', '.wav', '.aif', '.caf', '.m4a'],
}
# The packet decoder targets and the codec directories FuzzSeedConverter writes for them.
SEED_CODECS = {
    'image:ImageVideoFuzzTest.mjpeg': ['mjpeg'], 'image:ImageVideoFuzzTest.vp8': ['vp8'],
    'audio:AudioFuzzTest.opus': ['opus'], 'audio:AudioFuzzTest.vorbis': ['vorbis'],
    'audio:AudioFuzzTest.flac': ['flac'], 'audio:AudioFuzzTest.alac': ['alac'], 'audio:AudioFuzzTest.mp3': ['mp3'],
    'video:VideoFuzzTest.vp9': ['vp9'], 'video:VideoFuzzTest.av1': ['av1'],
    'video:VideoFuzzTest.av1Metadata': ['av1'], 'mpeg:MpegFuzzTest.h264Layers': ['h264'],
    'mpeg:MpegFuzzTest.aacMetadata': ['aac'], 'mpeg:MpegFuzzTest.h264': ['h264'],
    'mpeg:MpegFuzzTest.hevc': ['hevc'], 'mpeg:MpegFuzzTest.hevcLayers': ['hevc'], 'mpeg:MpegFuzzTest.aac': ['aac'],
    'mpeg:MpegFuzzTest.amrNb': ['amr_nb'], 'mpeg:MpegFuzzTest.amrWb': ['amr_wb'], 'mpeg:MpegFuzzTest.ac3': ['ac3'],
    'mpeg:MpegFuzzTest.eac3': ['eac3'], 'mpeg:MpegFuzzTest.eac3Holdback': ['eac3'],
    'mpeg:MpegFuzzTest.eac3Objects': ['eac3'],
}
CONTAINER_EXTENSIONS = ['.webm', '.mkv', '.mp4', '.mov', '.ogg', '.opus', '.flac', '.mp3', '.m4a', '.aac', '.amr',
                        '.ts', '.3gp', '.ogv', '.mka']


def limits():
    """Returns the largest input of each target of targets.tsv, by name."""
    if not limits.read:
        for line in TARGETS_FILE.read_text(encoding='utf-8').splitlines():
            if line and not line.startswith('#'):
                name, size, _ = line.split('\t')
                limits.read[name] = int(size)
    return limits.read


limits.read = {}


class Target:
    def __init__(self, module, package, cls, method, framed):
        self.module, self.package, self.cls, self.method, self.framed = module, package, cls, method, framed
        self.max_len = limits().get(self.name)

    @property
    def name(self):
        return f'{self.module}:{self.cls}.{self.method}'

    @property
    def qualified(self):
        return f'{self.package}.{self.cls}'

    @property
    def structured(self):
        return self.module == STRUCTURED

    @property
    def slug(self):
        return f'smalt_{self.module}_{self.cls}_{self.method}'

    @property
    def inputs(self):
        return (ROOT / self.module / 'src' / 'test' / 'resources' / self.package.replace('.', '/')
                / f'{self.cls}Inputs' / self.method)

    @property
    def regressions(self):
        return ROOT / self.module / 'src' / 'test' / 'resources' / 'fuzz-regressions' / self.cls / self.method

    @property
    def work(self):
        return WORK / self.slug


def discover():
    found = []
    for module in MODULES:
        for source in sorted((ROOT / module / 'src' / 'test' / 'java').rglob('fuzz/*FuzzTest.java')):
            text = source.read_text(encoding='utf-8')
            package = re.search(r'^package\s+([\w.]+);', text, re.M).group(1)
            for match in re.finditer(r'@FuzzTest[^\n]*\n\s*(?:public\s+)?void\s+(\w+)\s*\(byte\[\]\s+\w+\)(?:\s*throws\s+[\w.,\s]+?)?\s*\{', text):
                body = text[match.end():text.find('\n    }', match.end())]
                framed = ('FuzzMedia.video(' in body or 'FuzzMedia.videoAlpha(' in body or 'FuzzMedia.audio(' in body
                          or 'FuzzPackets' in body or 'FuzzPresentations' in body)
                found.append(Target(module, package, source.stem, match.group(1), framed))
    missing = [t.name for t in found if t.max_len is None]
    if missing:
        sys.exit(f'{TARGETS_FILE} gives no input limit for {", ".join(missing)}')
    return found


def select(targets, spec, structured=False):
    if not spec:
        return [t for t in targets if structured or not t.structured]
    if spec.startswith('@'):
        spec = ','.join(line.strip() for line in Path(spec[1:]).read_text().splitlines()
                        if line.strip() and not line.startswith('#'))
    chosen = []
    for item in [part.strip() for part in spec.split(',') if part.strip()]:
        shard = re.fullmatch(r'shard=(\d+)/(\d+)', item)
        if shard:
            k, n = int(shard.group(1)), int(shard.group(2))
            matches = [t for i, t in enumerate(select(targets, None)) if i % n == k % n]
        elif ':' in item:
            module, rest = item.split(':', 1)
            matches = [t for t in targets if t.module == module
                       and (f'{t.cls}.{t.method}' == rest or t.cls == rest)]
        else:
            matches = [t for t in targets if t.module == item]
        if not matches:
            sys.exit(f'no target matches {item}')
        chosen.extend(t for t in matches if t not in chosen)
    return chosen


def java():
    home = os.environ.get('JAVA_HOME')
    executable = 'java.exe' if os.name == 'nt' else 'java'
    return str(Path(home) / 'bin' / executable) if home else executable


def maven(arguments, online):
    # online, Maven's warnings stay visible: they name the status of a download that fails, such as 429
    command = ['mvn.cmd' if os.name == 'nt' else 'mvn', '-B', '-ntp'] + ([] if online else ['-q', '-o']) + arguments
    print('+', ' '.join(command), flush=True)
    subprocess.run(command, cwd=ROOT, check=True)


def build(modules, online=False):
    maven(['-pl', ','.join(modules), '-am', 'test-compile',
           'org.apache.maven.plugins:maven-dependency-plugin:build-classpath',
           '-Dmdep.includeScope=test', f'-Dmdep.outputFile=target/{CLASSPATH_FILE}'], online)


def classpath(module):
    recorded = ROOT / module / 'target' / CLASSPATH_FILE
    if not recorded.is_file():
        sys.exit(f'{recorded} is missing: run "fuzz.py build" first')
    entries = [ROOT / module / 'target' / 'test-classes', ROOT / module / 'target' / 'classes']
    for entry in recorded.read_text(encoding='utf-8').strip().split(os.pathsep):
        if not entry:
            continue
        path = Path(entry)
        smalt = re.fullmatch(r'smalt-(\w+)-[^/\\]*?(-tests)?\.jar', path.name)
        if smalt:
            # a sibling module outside the reactor run: use this tree's output, never an installed jar
            path = ROOT / smalt.group(1) / 'target' / ('test-classes' if smalt.group(2) else 'classes')
        if path not in entries:
            entries.append(path)
    return entries


def command(target, arguments, memory=1536, cp=None, java_binary=None):
    cp = cp if cp is not None else os.pathsep.join(str(entry) for entry in classpath(target.module))
    flags, extra = JVM_FLAGS, []
    if target.structured:
        flags = flags + [f'-Dsmalt.structured.out={target.work / "structured"}']
        # the fuzzer is to look for new code of Smalt, not of the harness that judges it
        extra = ['--instrumentation_excludes=' + os.pathsep.join(
            f'com.github.auties00.smalt.{package}.**' for package in ('testkit', 'harness', 'property')),
                 # the harness serves its files over HTTP on this machine and starts the outside tools: no attacks
                 '--disabled_hooks=' + os.pathsep.join(f'com.code_intelligence.jazzer.sanitizers.{hook}' for hook in (
                     'ServerSideRequestForgery', 'OsCommandInjection', 'FilePathTraversal'))]
    return ([java_binary or java()] + flags + [f'-Xmx{memory}m', '-cp', cp, DRIVER,
            f'--target_class={target.qualified}', f'--target_method={target.method}', INSTRUMENT] + extra + arguments)


FORKS, FORKS_LOCK = set(), threading.Lock()


def fork():
    """Returns the lowest number that no process beside this one has: each writes its files in folders of its own."""
    with FORKS_LOCK:
        number = next(number for number in itertools.count(1) if number not in FORKS)
        FORKS.add(number)
    return number


def structured_tool(arguments, cwd, planted=(), seconds=None, may_miss=()):
    """Returns a finished run of the tool that prints, shrinks and encodes the descriptions of structured inputs."""
    cp = os.pathsep.join([str(Path(directory).resolve()) for directory in planted]
                         + [str(entry) for entry in classpath(STRUCTURED)])
    number = fork()
    # with the process of this script, as another run may use the same folder at the same time
    line = [java()] + JVM_FLAGS + ['-Xmx1536m', f'-Dsmalt.test.fork=fork-{os.getpid()}{number:03}', '-cp', cp, STRUCTURED_TOOL]
    line += [str(argument) for argument in arguments]
    process = start(line, cwd=cwd, env=environment(may_miss), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8',
                    errors='replace')
    try:
        text = process.communicate(timeout=seconds)[0]
    except subprocess.TimeoutExpired:
        end(process)
        text = process.communicate()[0] + f'\nstopped after {seconds} s\n'
    RUNNING.discard(process)
    FORKS.discard(number)
    return subprocess.CompletedProcess(line, process.returncode, text)


def descriptions(file):
    """Returns the lines of a list of descriptions, each with what its second column expects: `refused`, for one the
    generator may produce and the domain may refuse, or `unchanged: <why>`, for one a planted bug does not touch."""
    expected = {}
    for number, line in enumerate(Path(file).read_text(encoding='utf-8').splitlines(), 1):
        if not line.strip() or line.startswith('#'):
            continue
        text, _, note = (part.strip() for part in line.partition('\t'))
        if note and note != 'refused' and not re.fullmatch(r'unchanged: \S.*', note):
            sys.exit(f'{file}:{number}: the second column is "refused" or "unchanged: <why>", not "{note}"')
        if text in expected:
            sys.exit(f'{file}:{number}: this description is in the list twice')
        expected[text] = note
    return expected


def batch_results(file):
    """Returns the descriptions a run planned, what became of those that ended, and those that ended more than once."""
    planned, rows, repeated = [], {}, []
    for line in Path(file).read_text(encoding='utf-8').splitlines() if Path(file).exists() else []:
        try:
            line = json.loads(line)
        except ValueError:
            # the JVM was stopped in the middle of it
            continue
        if 'planned' in line:
            # each process that shares the list writes its own part
            planned += line['planned']
        else:
            if line['input'] in rows:
                repeated.append(line['input'])
            rows[line['input']] = line
    return planned, rows, repeated


def missing(row):
    """Returns the first reason of a result that names something the machine lacks, or None."""
    reasons = [re.match(r'\[([a-z-]+:[^]]*)]', skip) for skip in row.get('skips', [])]
    return next((reason.group(1) for reason in reasons if reason and reason.group(1).split(':')[0] not in DOES_NOT_APPLY),
                None)


# a way of FuzzRun.sampled that did not run
REDUCED = re.compile(r': way \d+ of \d+$')


def count_batch(expected, rows, control=None):
    """Counts what became of the lines of a list; control is what they gave without the planted bug."""
    counts = Counts(len(expected))
    counts.unchanged = None if control is None else []
    for text, note in expected.items():
        row = rows.get(text)
        if row is None:
            continue
        if 'refused' in row:
            if note == 'refused':
                counts.expected_rejections += 1
            else:
                counts.rejected.append(f'{text}: {plain(row["refused"])}')
        elif missing(row):
            counts.skip(text, missing(row))
        elif not row.get('looked') and not row['failures'] and row.get('skips'):
            # the tool that makes the file could not, or nothing looked at a result
            counts.skip(text, (re.findall(r'\[([a-z-]+:[^]]*)]', row['skips'][0]) or ['no reason'])[0])
        elif not row.get('looked') and not row['failures']:
            counts.rejected.append(f'{text}: no rule looked at a result, and no reason was given')
        else:
            counts.run += 1
            if control is not None and control.get(text, {}).get('failures') == row['failures']:
                if note.startswith('unchanged: '):
                    counts.expected_unchanged += 1
                else:
                    counts.unchanged.append(text)
    return counts


def file_checks(rows):
    """Returns the lines that say which checks of the files a run applied, and why it does not count if it was a reduced
    one: a way that a hash of the input chose, or a tool that does not say what it ran."""
    ran = [row for row in rows if 'refused' not in row]
    checks, left = collections.Counter(), collections.Counter()
    for row in ran:
        checks.update(row.get('checks', {}).keys())
        left.update(row.get('leftOut', []))
    lines = ['checks of the files, with the number of inputs each ran on: '
             + (', '.join(f'{name} {count}' for name, count in checks.items()) or 'NONE')]
    lines.append('checks of the files that were left out: '
                 + (', '.join(f'{name} {count}' for name, count in sorted(left.items())) or 'none'))
    problems = [f'a reduced run: {count} inputs did not run {name}, which their hash left out'
                for name, count in sorted(left.items()) if REDUCED.search(name)]
    silent = sum('checks' not in row or 'leftOut' not in row for row in ran)
    if silent:
        problems.append(f'{silent} results do not say which checks of the files ran')
    return lines, problems


# what a planted bug says when it fails by itself: its own mark, a call by reflection that does not fit, or a time made
# of the value that stands for no time
SELF = re.compile(r'PLANT FAILED ITSELF|wrong number of arguments|argument type mismatch'
                  r'|object is not an instance of declaring class|-92233720368547[67]\d{4}\b')


def failed_plants(expected, rows, control):
    """Returns the lines where a planted bug failed by itself, which proves nothing about the check."""
    return [text for text in expected for failure in rows.get(text, {}).get('failures', [])
            if SELF.search(failure['message']) and failure not in control.get(text, {}).get('failures', [])]


EXPECTED = Path(__file__).parent / 'structured-failures.tsv.gz'


def first_line(message):
    return (message.splitlines() or [''])[0].replace('\t', ' ')


def says(message, same):
    """Returns what two messages are compared by, as Structured.says does: of a file that another build of ffmpeg or mkvmerge
    made, all but the numbers; of the same one the numbers too, but for the digits of a measured one behind the sixth."""
    if same:
        return re.sub(r'(\.\d{6})\d+', r'\1', message.strip())
    return re.sub(r'-?\d+(\.\d+)?(E-?\d+)?', '#', message.strip())


def made(row):
    """The hash of the file that another program made for a description, None where Smalt alone made it."""
    return row.get('facts', {}).get('made')


def read_expected(file):
    """Returns the failures that the unchanged Smalt has, by description: for each signature the first line of the message."""
    expected = {}
    with gzip.open(file, 'rt', encoding='utf-8') as lines:
        for line in lines:
            text, *failure = line.rstrip('\n').split('\t')
            expected.setdefault(text, {})
            if failure:
                # the hash of the file has no bug: its signature is empty
                expected[text][failure[1]] = (failure[0], failure[2])
    return expected


def write_expected(file, rows):
    with open(file, 'wb') as raw, gzip.GzipFile(fileobj=raw, mode='wb', mtime=0, filename='') as out:
        for text, row in sorted(rows.items()):
            out.write(f'{text}\n'.encode())
            if made(row):
                out.write('\t'.join([text, 'made', '', made(row)]).encode() + b'\n')
            for failure in sorted(row['failures'], key=lambda one: one['signature']):
                out.write('\t'.join([text, failure['bug'], failure['signature'], first_line(failure['message'])]).encode() + b'\n')


def other_files(expected, rows):
    """Returns the descriptions of which a tool made another file than when the failures were saved: their numbers are not
    compared. In CI, with the same tools, there should be none."""
    return [text for text, row in rows.items() if text in expected and made(row) != expected[text].get('', ('', None))[1]]


def unexpected(expected, rows):
    """Compares the failures of each description with those of the unchanged Smalt. A change that brings a bug with a number
    to an input that did not have it, or makes it say something else there, is a new failure although the bug is known.
    Returns what is new or changed, and what is gone, as lines. What differs between threads comes and goes by itself."""
    bad, gone = [], []
    for text, row in rows.items():
        before = expected.get(text)
        now = {failure['signature']: (failure['bug'], first_line(failure['message'])) for failure in row.get('failures', [])}
        same = before is None or made(row) == before.pop('', ('', None))[1]
        if before is None:
            bad += [f'NOT COMPARED, no expected failures of {text}'] if now else []
            continue
        for signature, (bug, message) in now.items():
            race = '/threads/' in signature and bug != 'NEW'
            if signature not in before and not race:
                bad.append(f'NEW HERE {bug} {signature}\n         {text}\n         {message}')
            elif signature in before and says(before[signature][1], same) != says(message, same) and not race:
                bad.append(f'CHANGED  {bug} {signature}\n         {text}\n         now: {message}\n         was: '
                           + before[signature][1])
        gone += [f'GONE     {bug} {signature}\n         {text}' for signature, (bug, _) in before.items()
                 if signature not in now and '/threads/' not in signature]
    return bad, gone


def saved_descriptions():
    """Returns the saved descriptions of media, as the lines of a list."""
    directory = ROOT / 'it/src/test/resources/fuzz-regressions/StructuredFuzzTest'
    return ['|'.join(line for line in path.read_text(encoding='utf-8').splitlines() if line and line[0] != '#')
            for kind in ('media', 'damage') for path in sorted((directory / kind).glob('*.txt'))]


def whole_list():
    """Returns the descriptions that the table of what is compared stands on."""
    return list(dict.fromkeys([*descriptions(Path(__file__).parent / 'structured-media.lst'), *saved_descriptions()]))


def compared(results, page=None, save=False, smaller=False):
    """Prints what the inputs of a whole list compared, and returns what is wrong with it."""
    rows, containers = table.read(results)
    states, problems, refused = table.judge(rows, containers)
    text = table.page(states, refused)
    print('\n'.join(line for line in text.splitlines()[2:5] if line))
    if page:
        Path(page).write_text(text, encoding='utf-8', newline='\n')
    if save:
        for line in table.save(states, smaller):
            print('taken away: ' + line)
    return problems


def run_list(source, out, args):
    """Runs a list, in --jobs processes at once that each take every so many-th line, and returns how it ended."""
    if args.jobs < 2:
        return structured_tool(['batch', source, out], WORK, args.planted + args.classes, args.time, args.may_miss)
    lines = [line for line in source.read_text(encoding='utf-8').splitlines() if line.strip() and line[0] != '#']
    parts = []
    for job in range(min(args.jobs, len(lines))):
        part = out.with_name(f'{out.stem}-{job}.lst')
        part.write_text(''.join(f'{line}\n' for line in lines[job::args.jobs]), encoding='utf-8')
        parts.append(part)
    with concurrent.futures.ThreadPoolExecutor(len(parts)) as pool:
        ended = list(pool.map(lambda part: structured_tool(
            ['batch', part, part.with_suffix('.jsonl')], WORK, args.planted + args.classes, args.time, args.may_miss), parts))
    # one that ended early left the lines behind it out, which the count of the whole list then names
    out.write_text(''.join(part.with_suffix('.jsonl').read_text(encoding='utf-8') for part in parts
                           if part.with_suffix('.jsonl').exists()), encoding='utf-8')
    return next((result for result in ended if result.returncode), ended[0])


def batch(args):
    """Runs a list of descriptions, states what became of each, and returns the exit code."""
    expected = descriptions(args.list)
    source = Path(args.list).resolve()
    if args.saved:
        expected.update((text, '') for text in saved_descriptions() if text not in expected)
        WORK.mkdir(parents=True, exist_ok=True)
        source = WORK / 'whole.lst'
        source.write_text(''.join(f'{text}\n' for text in expected), encoding='utf-8')
    out = Path(args.out).resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    out.unlink(missing_ok=True)
    WORK.mkdir(parents=True, exist_ok=True)
    control = None
    if args.control:
        control = batch_results(args.control)[1]
        # one that was refused there, or that missed a tool, differs from anything
        without = [text for text, note in expected.items() if note != 'refused'
                   and (not (control.get(text, {}).get('looked') or control.get(text, {}).get('failures'))
                        or missing(control[text]))]
        if without:
            sys.exit(f'{args.control} has no result for {len(without)} of the descriptions, for example {without[0]}')
    elif args.planted:
        sys.exit('a planted bug needs --control, the results of the same list without it')
    result = run_list(source, out, args)
    _, rows, repeated = batch_results(out)
    new = 0
    for text in expected:
        for failure in rows.get(text, {}).get('failures', []):
            new += failure['bug'] == 'NEW'
            if failure['bug'] == 'NEW' or args.known:
                print(f'{failure["bug"]:6} {failure["signature"]}\n         {text}\n         {failure["message"]}')
    worse = []
    if args.expect:
        ended = {text: rows[text] for text in expected if text in rows}
        if args.save_expected:
            if len(ended) < len(expected):
                sys.exit(f'{len(expected) - len(ended)} descriptions did not end: nothing is saved')
            write_expected(EXPECTED, ended)
        other = other_files(read_expected(EXPECTED), ended)
        if other:
            print(f'::warning::{len(other)} descriptions have another file of ffmpeg or mkvmerge than the one saved: their numbers '
                  f'were not compared, for example {other[0]}')
        worse, gone = unexpected(read_expected(EXPECTED), ended)
        print('\n'.join(gone + worse))
        print(f'against the unchanged Smalt: {len(worse)} failures new or other in their input, {len(gone)} gone')
    counts = count_batch(expected, rows, control)
    counts.repeated = repeated
    problems = counts.problems(args.may_miss)
    if control is not None and counts.run and counts.run == counts.expected_unchanged + len(counts.unchanged):
        problems.append('a bug was planted, and no description changed')
    broken = [] if control is None else list(dict.fromkeys(failed_plants(expected, rows, control)))
    if broken:
        problems.append(f'the planted bug failed by itself in {len(broken)} descriptions, for example {broken[0]}')
    if result.returncode:
        problems.append(f'the tool ended with {result.returncode}: {plain(result.stdout.strip()[-300:], 300)}')
    lines, reduced = file_checks([rows[text] for text in expected if text in rows])
    problems += reduced
    print('\n'.join(lines))
    if args.table:
        problems += compared([out], args.table)
    differences = collections.Counter(one for row in rows.values() for one in row.get('differences', []))
    if differences:
        print('legitimate differences: ' + ', '.join(f'{one} ({count})' for one, count in sorted(differences.items())))
    print(f'{counts.line()}, new failures {new}; {out}')
    for problem in problems:
        print(f'the run does not count: {problem}')
    # with a planted bug a failure is what the run is for
    return 1 if problems or (new or worse) and control is None else 0


def hosted_vectors():
    """Returns the vectors directory of the hosted test data (see tools/testdata/testdata.py)."""
    configured = os.environ.get('SMALT_TESTDATA', '').strip()
    return (Path(configured) if configured else Path.home() / '.smalt' / 'testdata') / 'vectors'


def listing(directory):
    """Returns the files of a directory with their sizes; read once, since the hosted data holds thousands."""
    if directory not in listing.read:
        with os.scandir(directory) as entries:
            listing.read[directory] = [(Path(entry.path), entry.stat().st_size) for entry in entries if entry.is_file()]
    return listing.read[directory]


listing.read = {}


def cached_files(extensions, largest):
    """Returns the hosted vectors with one of the extensions and at most a size, in the order of their names."""
    cache = hosted_vectors()
    if not cache.is_dir():
        return []
    files = [path for path, size in listing(cache) if path.suffix.lower() in extensions and 0 < size <= largest]
    archive = cache / 'PngSuite-2017jul19.tgz'
    if '.png' in extensions and archive.is_file():
        extracted = WORK / 'pngsuite'
        if not extracted.is_dir():
            extracted.mkdir(parents=True)
            with tarfile.open(archive) as tar:
                members = [member for member in tar.getmembers() if member.isfile()
                           and member.name.endswith('.png') and '..' not in member.name]
                for member in members:
                    member.name = Path(member.name).name
                    tar.extract(member, extracted)
        files.extend(sorted(extracted.rglob('*.png')))
    return sorted(files)


def spread(files, count=MAX_EXTRA_SEEDS):
    """Returns at most count of the files, evenly spread over their sizes, the smallest and the largest among them."""
    ordered = sorted(files, key=lambda path: (path.stat().st_size, path.name))
    if len(ordered) <= count:
        return ordered
    return [ordered[index * (len(ordered) - 1) // (count - 1)] for index in range(count)]


def vector_seeds(target):
    """Returns the hosted vectors that seed a target as they are."""
    return spread(cached_files(set(SEED_EXTENSIONS.get(target.name, [])), target.max_len))


def cue_time(milliseconds, separator):
    seconds, rest = divmod(milliseconds, 1000)
    return f'{seconds // 3600:02}:{seconds // 60 % 60:02}:{seconds % 60:02}{separator}{rest:03}'


def long_seeds(target):
    """Returns inputs of a realistic length for the formats whose hosted vectors are all short, by file name."""
    if target.name in ('core:DemuxerFuzzTest.subRip', 'core:DemuxerFuzzTest.webVtt'):
        subrip = target.method == 'subRip'
        cues = [('' if subrip else 'WEBVTT\n\n')]
        for number in range(1, 1501):
            start = number * 4000 + number * 37 % 900
            end = start + 1200 + number * 53 % 2500
            times = ' --> '.join(cue_time(time, ',' if subrip else '.') for time in (start, end))
            cues.append(f'{number}\n{times}\nThe {number}th line of a film,\nwith <i>another</i> below it.\n\n')
        return {'film' + ('.srt' if subrip else '.vtt'): ''.join(cues).encode()}
    if target.name == 'core:DemuxerFuzzTest.amr':
        # every frame of the format stands alone, so that repeated frames are a valid longer recording
        long = {}
        for magic in (b'#!AMR\n', b'#!AMR-WB\n'):
            source = next(path for path in sorted(target.inputs.glob('valid-*')) if path.read_bytes().startswith(magic))
            frames = source.read_bytes()[len(magic):]
            long['long-' + source.name] = magic + frames * (128 * 1024 // len(frames))
        return long
    return {}


def export_vectors(targets, out):
    vectors = Path(out) / 'vectors'
    vectors.mkdir(parents=True, exist_ok=True)
    chosen = {path for target in targets for path in vector_seeds(target)}
    if any(target.name in SEED_CODECS for target in targets):
        chosen.update(cached_files(set(CONTAINER_EXTENSIONS), MAX_CONVERTED_FILE))
    if not chosen:
        sys.exit(f'{hosted_vectors()} holds no vector: pull the hosted test data first')
    for path in chosen:
        shutil.copyfile(path, vectors / path.name)
    print(f'copied {len(chosen)} vectors, {sum(path.stat().st_size for path in chosen) >> 20} MiB, to {vectors}')


def gather_seeds(targets):
    if not hosted_vectors().is_dir():
        # without them a target starts from its committed seeds alone, which are a few kilobytes each
        print(f'warning: {hosted_vectors()} does not exist: no hosted vector seeds a target')
    converted = WORK / 'converted'
    framed = [t for t in targets if t.name in SEED_CODECS]
    if framed and not converted.is_dir():
        containers = [str(path) for path in cached_files(set(CONTAINER_EXTENSIONS), MAX_CONVERTED_FILE)]
        if containers:
            converted.mkdir(parents=True)
            cp = os.pathsep.join(str(entry) for entry in classpath('core'))
            for start in range(0, len(containers), 200):
                subprocess.run([java()] + JVM_FLAGS + ['-cp', cp,
                                'com.github.auties00.smalt.testkit.fuzz.FuzzSeedConverter', str(converted),
                                str(CONVERTED_MAX_BYTES), str(CONVERTED_MAX_PACKETS)]
                           + containers[start:start + 200], check=False)
    for target in targets:
        seeds = target.work / 'seeds'
        shutil.rmtree(seeds, ignore_errors=True)
        seeds.mkdir(parents=True)
        sources = vector_seeds(target)
        for codec in SEED_CODECS.get(target.name, []):
            directory = converted / codec
            if directory.is_dir():
                sources.extend(spread([path for path in directory.iterdir() if path.stat().st_size <= target.max_len]))
        for source in sources:
            shutil.copyfile(source, seeds / source.name)
        for name, content in long_seeds(target).items():
            (seeds / name).write_bytes(content)
        sizes = [path.stat().st_size for path in seeds.iterdir()]
        largest = max(sizes, default=0)
        print(f'{target.name}: {len(sizes)} extra seeds, the largest of {largest} bytes, limit {target.max_len}')


def corpus_dirs(target):
    dirs = [target.work / 'corpus']
    # a finding of a structured target is saved as text, which the fuzzer has no use for
    for extra in (target.inputs, target.work / 'seeds') + (() if target.structured else (target.regressions,)):
        if extra.is_dir() and any(extra.iterdir()):
            dirs.append(extra)
    return dirs


# The size from which a corpus is pruned, and never to less than two fifths in one run: a demuxer that refuses every file
# left a third of its corpus, one that works three quarters, and half of one that was merged with its seeds again. The
# shares of a smaller one do not tell the two apart, and there is nothing to win.
PRUNED_AT_ONCE = 40
# The share of its last coverage a target has to reach when nothing new was found: which code runs varies a little.
USUAL_COVERAGE = 0.8

RUNNING = set()
STOPPING = threading.Lock()


def start(command, **options):
    """Starts a fuzzer that ends with this program."""
    with STOPPING:
        # a group of its own on Linux: libFuzzer merges in processes of its own, which are to end with it
        process = subprocess.Popen(command, start_new_session=os.name != 'nt', **options)
        RUNNING.add(process)
    return process


def end(process):
    """Ends a process and those it started."""
    if os.name == 'nt':
        subprocess.run(['taskkill', '/F', '/T', '/PID', str(process.pid)], stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, check=False)
        process.kill()
    else:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


def stop_all(*_):
    """Ends this program and every fuzzer it started. The fuzzers of "budget" belong to threads, which no signal reaches."""
    # never given back, so that no thread starts another one
    STOPPING.acquire(timeout=10)
    for process in list(RUNNING):
        if process.poll() is None:
            end(process)
    os._exit(143)


def fuzz(target, seconds, timeout, memory, keep_going=1):
    """Fuzzes a target for some seconds, counted from the end of the replay of its corpus, and returns what it measured."""
    corpus = target.work / 'corpus'
    findings = target.work / 'findings'
    corpus.mkdir(parents=True, exist_ok=True)
    findings.mkdir(parents=True, exist_ok=True)
    # the name of a finding is the hash of its input, so that one found again replaces the file of an earlier run
    before = {path: path.stat().st_mtime_ns for path in findings.iterdir()}
    inputs = [path.stat().st_size for directory in corpus_dirs(target) for path in directory.iterdir()]
    stop = target.work / 'stop'
    stop.unlink(missing_ok=True)
    # libFuzzer counts -max_total_time from its start, so a large corpus would use it up before the first new input;
    # it is told to stop by a file instead. The bound on the whole run is given all the same, since Jazzer ends a @FuzzTest
    # after its maxDuration, five minutes by default, when none is given
    if target.structured:
        timeout = max(timeout, STRUCTURED_TIMEOUT)
    longest = MAX_REPLAY_SECONDS + seconds + timeout + STOP_GRACE_SECONDS
    arguments = [str(path) for path in corpus_dirs(target)] + [
        f'-max_len={target.max_len}', f'-max_total_time={longest}', f'-stop_file={stop}',
        f'-timeout={timeout}', f'-rss_limit_mb={memory + 1024}', f'-artifact_prefix={findings}{os.sep}', '-print_final_stats=1', f'--keep_going={keep_going}']
    if target.structured:
        # a description has all its bytes from the start, so libFuzzer must not begin with short inputs
        arguments.append('-len_control=0')
        shutil.rmtree(target.work / 'structured', ignore_errors=True)
    if target.framed:
        dictionary = target.work / 'marker.dict'
        dictionary.write_text(MARKER_DICTIONARY)
        arguments.append(f'-dict={dictionary}')
    log = target.work / 'fuzz.log'
    started = time.monotonic()
    replaying = fuzzing = None
    problem = ''
    with open(log, 'w', encoding='utf-8', errors='replace') as out:
        process = start(command(target, arguments, memory), stdout=out, stderr=subprocess.STDOUT,
                        cwd=target.work if target.structured else None, env=environment(()))
        progress = Progress(log)
        try:
            while process.poll() is None:
                time.sleep(0.2)
                now = time.monotonic()
                progress.read()
                if replaying is None and progress.replaying:
                    replaying = now
                if fuzzing is None and progress.fuzzing:
                    fuzzing = now
                if fuzzing is None and now - started > MAX_REPLAY_SECONDS:
                    problem = f'the replay of the corpus did not finish in {MAX_REPLAY_SECONDS} s'
                elif fuzzing is not None and now - fuzzing >= seconds:
                    if not stop.exists():
                        # libFuzzer looks for bytes, not for the file
                        stop.write_text('stop')
                    elif now - fuzzing > seconds + timeout + STOP_GRACE_SECONDS:
                        problem = 'the fuzzer did not stop'
                if problem:
                    end(process)
                    process.wait()
        finally:
            if process.poll() is None:
                end(process)
                process.wait()
            RUNNING.discard(process)
    ended = time.monotonic()
    stop.unlink(missing_ok=True)
    text = log.read_text(encoding='utf-8', errors='replace')
    created = sorted(path for path in findings.iterdir() if before.get(path) != path.stat().st_mtime_ns)
    fuzzed = ended - fuzzing if fuzzing else 0.0
    thrown = len(re.findall(r'^== Java Exception: |ERROR: libFuzzer: ', text, re.M))
    found = any(path.name.startswith(FINDING_PREFIXES) for path in created)
    if not problem and thrown > 0 and not found:
        problem = f'{thrown} failures in the log without an input'
    elif not problem and process.returncode == 0 and not found and fuzzed < seconds:
        problem = f'fuzzed for {fuzzed:.0f} of {seconds} s'
    if target.structured:
        shrink(target, [path for path in created if path.name.startswith(FINDING_PREFIXES)])
    return {'target': target, 'prune': 0.0, 'code': process.returncode, 'problem': problem, 'log': log,
            'findings': [path for path in created if path.name.startswith(FINDING_PREFIXES)],
            'slow': [path for path in created if path.name.startswith('slow-unit-')],
            'corpus_files': len(inputs), 'corpus_bytes': sum(inputs), 'largest': max(inputs, default=0),
            'startup': (replaying or ended) - started,
            'replay': (fuzzing or ended) - replaying if replaying else 0.0,
            'fuzzing': fuzzed, 'judged': not target.structured
            or any(report['judges'] for report in statistics([target.work]).values()), **measure(text)}


def for_children(line):
    """Gives Jazzer's options as system properties too: the processes libFuzzer merges in get those alone."""
    names = ('target_class', 'target_method', 'instrumentation_includes', 'instrumentation_excludes', 'disabled_hooks')
    return line[:1] + [f'-Djazzer.{option[2:]}' for option in line if option.startswith('--')
                       and option[2:].split('=')[0] in names] + line[1:]


def prune(target, timeout, memory):
    """Leaves in the corpus of a target only the inputs that add coverage, and returns the seconds it took. A corpus
    that cannot be pruned stays as it is: the file "pruned" tells which happened."""
    corpus, kept, marker = target.work / 'corpus', target.work / 'corpus.pruned', target.work / 'pruned'
    marker.unlink(missing_ok=True)
    shutil.rmtree(kept, ignore_errors=True)
    if not corpus.is_dir() or sum(1 for _ in corpus.iterdir()) < PRUNED_AT_ONCE:
        return 0.0
    kept.mkdir()
    started = time.monotonic()
    before = sum(1 for _ in corpus.iterdir())
    arguments = [str(kept), str(corpus), '-merge=1', f'-max_len={target.max_len}', f'-timeout={timeout}',
                 f'-rss_limit_mb={memory + 1024}', f'-artifact_prefix={target.work}{os.sep}merge-']
    # what the fuzzing did is in "structured", which the replay of the corpus must not replace
    line = [option.replace(str(target.work / 'structured'), str(target.work / 'prune-statistics'))
            if option.startswith('-Dsmalt.structured.out=') else option
            for option in for_children(command(target, arguments, memory))]
    with open(target.work / 'prune.log', 'w', encoding='utf-8', errors='replace') as out:
        try:
            process = start(line, stdout=out, stderr=subprocess.STDOUT,
                            cwd=target.work if target.structured else None)
            code = process.wait(2 * MAX_REPLAY_SECONDS)
        except subprocess.TimeoutExpired:
            end(process)
            process.wait()
            code = 'timeout'
        RUNNING.discard(process)
    after = sum(1 for _ in kept.iterdir())
    # inputs lose their worth slowly. When most lose it at once, the code they reach is broken, not the corpus
    if code == 0 and 0 < after <= before and after * 5 >= before * 2:
        shutil.rmtree(corpus)
        kept.rename(corpus)
        marker.write_text(f'{before} inputs before, {after} after\n')
    else:
        print(('::warning title=Fuzzing::' if os.environ.get('GITHUB_ACTIONS') else '')
              + f'{target.name}: the corpus was not pruned (exit {code}, {after} of {before} inputs)', flush=True)
        shutil.rmtree(kept, ignore_errors=True)
    return time.monotonic() - started


def shrink(target, findings):
    """Writes the plainest description of each finding of a structured target into its directory "descriptions"."""
    if not findings or not SHRINK_TOTAL:
        return
    result = structured_tool(['shrink', target.method, target.work / 'descriptions',
                              min(SHRINK_SECONDS, SHRINK_TOTAL // len(findings))] + findings,
                             target.work)
    (target.work / 'shrink.log').write_text(result.stdout, encoding='utf-8')
    if result.returncode != 0:
        print(f'{target.name}: shrinking failed, see {target.work / "shrink.log"}', flush=True)


def statistics(directories):
    """Returns what the structured targets under directories did, by the name of their domain."""
    return {report['domain']: report for directory in directories
            for report in (json.loads(path.read_text(encoding='utf-8'))
                           for path in sorted(Path(directory).rglob('structured/*.json')))}


def hollow_inputs(report):
    """Returns how many inputs of a structured target nothing looked at, which count as not run, by reason."""
    hollow = report.get('hollow')
    if hollow is None:
        return 'NOT STATED'
    return f'{sum(hollow.values())}' + ''.join(f', {plain(reason)} {count}' for reason, count in hollow.items())


def sampling_line(targets):
    """Returns what a run says of the inputs of the byte targets, which do not get every check while they are fuzzed."""
    count = sum(not target.structured for target in targets)
    return (f'{count} targets fuzz bytes: where one has several ways to read an input, a new input went only one way, '
            'chosen by its hash (FuzzRun.sampled). This was a reduced run of their checks; the replay of a build runs '
            'all.') if count else ''


def structured_lines(directories):
    """Returns the page of the structured targets: the rates, the judges, and the known bugs, which never pass."""
    reports = statistics(directories)
    if not reports:
        return []
    lines = ['### Structured targets', '', '| Domain | Inputs | Hollow | Inputs/s | Judged | Tools | Not run |',
             '|---|---|---|---|---|---|---|']
    for domain, report in reports.items():
        judged = ', '.join(f'{count} {reason}' for reason, count in report['judged'].items()) or 'none'
        tools = ', '.join(f'{tool} {count}' for tool, count in report['judges'].items()) or 'NONE ANSWERED'
        missed = ', '.join(f'{plain(reason)} {count}' for reason, count in report['skips'].items())
        lines.append(f'| `{domain}` | {report["inputs"]} | {hollow_inputs(report)} | {report["inputs"] / max(1, report["seconds"]):.1f} | {judged}'
                     f' | {tools} | {missed} |')
    for domain, report in reports.items():
        applied = ', '.join(f'{name} {count}' for name, count in report.get('checks', {}).items())
        reduced = ', '.join(f'{name} {count}' for name, count in report.get('leftOut', {}).items()) \
            if 'leftOut' in report else 'NOT STATED'
        reduced = reduced or 'none'
        lines += ['', f'Checks of the files of `{domain}`, with the number of inputs each ran on: {applied or "none"}. '
                      f'Left out: {reduced}.']
    known = [(name, entry) for report in reports.values() for name, entry in report['known'].items()]
    for domain, report in reports.items():
        operations = report.get('operations', {})
        names = sorted({name.removesuffix(' idle') for name in operations})
        if names:
            counts = ((name, operations.get(name, 0), operations.get(f'{name} idle', 0)) for name in names)
            lines += ['', f'Operations of `{domain}` that ran, of those drawn (the others found a file they do not fit): '
                      + ', '.join(f'{name} {ran} of {ran + idle}' for name, ran, idle in counts) + '.']
    apart = [(signature, entry) for report in reports.values()
             for signature, entry in report.get('disagreements', {}).items()]
    if apart:
        lines += ['', 'Judges that do not agree with each other. No failure of Smalt, but one of them is wrong:', '',
                  '| Signature | Times | What they say |', '|---|---|---|']
        lines += [f'| `{plain(signature)}` | {entry["count"]} | {plain(entry["message"])} |'
                  for signature, entry in sorted(apart, key=lambda row: row[0])]
    if known:
        lines += ['', 'Known bugs that are not fixed, and so did not pass:', '', '| Bug | Times | Signature |',
                  '|---|---|---|']
        lines += [f'| {plain(name)} | {entry["count"]} | `{plain(entry["signature"])}` |'
                  for name, entry in sorted(known, key=lambda row: row[0])]
    return lines + ['']


class Progress:
    """Follows the log of a running fuzzer: when it starts to replay its corpus and when it has replayed it."""

    def __init__(self, log):
        self.log, self.position, self.tail = log, 0, ''
        self.replaying = self.fuzzing = False

    def read(self):
        with open(self.log, 'rb') as source:
            source.seek(self.position)
            data = source.read()
        self.position += len(data)
        text = self.tail + data.decode('utf-8', errors='replace')
        self.replaying = self.replaying or 'INFO: seed corpus: ' in text or 'A corpus is not provided' in text
        self.fuzzing = self.fuzzing or re.search(r'^#\d+\s+INITED', text, re.M) is not None
        self.tail = text[text.rfind('\n') + 1:]


def measure(text):
    """Returns the inputs a log of libFuzzer counts: those of the corpus, the new ones, and the coverage around them."""
    inited = re.search(r'^#(\d+)\s+INITED(?: cov: (\d+))?', text, re.M)
    replayed = int(inited.group(1)) if inited else 0
    counts = [int(count) for count in re.findall(r'^#(\d+)\s', text, re.M)]
    counts += [int(count) for count in re.findall(r'stat::number_of_executed_units:\s*(\d+)', text)]
    coverage = [int(value) for value in re.findall(r' cov: (\d+)', text)]
    return {'replayed': replayed, 'new': max(counts, default=0) - replayed if inited else 0,
            'added': len(re.findall(r'^#\d+\s+NEW ', text, re.M)),
            'cov_start': int(inited.group(2) or 0) if inited else 0, 'cov': coverage[-1] if coverage else 0}


def status(result):
    """Returns why the run of a target fails, or an empty text when it passes."""
    if result['findings']:
        return f'{len(result["findings"])} findings (exit {result["code"]})'
    if result['problem']:
        return result['problem']
    if result['code'] != 0:
        return f'exit {result["code"]}'
    if result['target'].structured and not result.get('judged', True):
        return 'no outside tool answered'
    if result['new'] <= 0:
        # a run that only replays its corpus has not fuzzed: it must not look like one that found nothing
        return 'no new input tried'
    if result['added'] == 0 and result['cov'] <= result['cov_start'] \
            and result['cov'] < USUAL_COVERAGE * result.get('usual', math.inf):
        # nothing new in half an hour is the lot of a target that has reached its code, not of one that never has
        return f'the coverage stayed at {result["cov"]}, ' + (
            f'usual is {result["usual"]:.0f}' if 'usual' in result else 'and no earlier run says that this is all')
    return ''


def report(result):
    failed = status(result)
    slow = f' slow={len(result["slow"])}' if result['slow'] else ''
    rate = result['new'] / result['fuzzing'] if result['fuzzing'] else 0
    print(f'{result["target"].name:48} {"FAILED: " + failed if failed else "ok"} start={result["startup"]:.0f}s '
          f'replay={result["replay"]:.0f}s/{result["replayed"]} fuzz={result["fuzzing"]:.0f}s new={result["new"]} '
          f'({rate:.1f}/s) added={result["added"]} cov={result["cov_start"]}->{result["cov"]}{slow}', flush=True)
    for path in result['findings']:
        print(f'    {path}')
    if failed:
        print(f'    log: {result["log"]}')


def usual_coverage(file):
    """Returns the coverage each target had when it was last fuzzed without a failure, from the times.tsv of a corpus."""
    found = {}
    if file and Path(file).is_file():
        with open(file, encoding='utf-8', newline='') as source:
            for row in csv.DictReader((line for line in source if not line.startswith('#')), delimiter='\t'):
                if row.get('cov'):
                    found[row['target']] = float(row['cov'])
    return found


MEASURES = ['startup', 'replay', 'prune', 'fuzzing', 'corpus_files', 'corpus_bytes', 'largest', 'replayed', 'new', 'added',
            'cov_start', 'cov']


def write_report(results, file):
    lines = ['\t'.join(['target', 'max_len', 'result'] + MEASURES)]
    for result in results:
        values = [f'{result[name]:.1f}' if isinstance(result[name], float) else str(result[name]) for name in MEASURES]
        lines.append('\t'.join([result['target'].name, str(result['target'].max_len), status(result) or 'ok'] + values))
    Path(file).write_text('\n'.join(lines) + '\n', encoding='utf-8')


def unapproved():
    """Returns what the targets accept and the owner has not approved, each entry with its reason."""
    rows = [line.split('\t') for line in DIFFERENCES_FILE.read_text(encoding='utf-8').splitlines()
            if line and not line.startswith('#')]
    return [(name, reason) for name, approved, reason in rows if approved != 'yes']


def plain(text, length=200):
    """Returns a text the fuzzer may have written as one line of printable ASCII without a Markdown or HTML mark."""
    text = re.sub(r'[^ -~]+', ' ', text)
    text = re.sub(r'[`|<>]', "'", text).replace('##[', '#[').strip()
    return text if len(text) <= length else text[:length - 3] + '...'


def failure(finding):
    """Returns what a finding threw and where, from the log ClusterFuzzLite or budget kept next to it."""
    kind = finding.name.split('-')[0]
    log = finding.with_name(finding.name + '.summary')
    if not log.is_file():
        log = finding.parent.parent / 'fuzz.log'
    if not log.is_file():
        return kind, ''
    lines = log.read_text(encoding='utf-8', errors='replace').splitlines()
    for index, line in enumerate(lines):
        thrown = re.match(r'== Java Exception: (.*)', line)
        if thrown:
            frames = [match.group(1) for match in (re.match(r'\s+at (com\.github\.auties00\.smalt\.\S+)', frame)
                                                   for frame in lines[index + 1:index + 60]) if match]
            own = [frame for frame in frames if '.testkit.' not in frame and 'FuzzTest.' not in frame]
            return thrown.group(1), (own or frames or [''])[0].replace('com.github.auties00.smalt.', '')
    for line in lines:
        error = re.search(r'ERROR: libFuzzer: (.*)', line)
        if error:
            return f'{kind}: {error.group(1)}', ''
    return kind, ''


def saved_inputs():
    return {hashlib.sha1(path.read_bytes()).hexdigest()
            for path in ROOT.glob('*/src/test/resources/fuzz-regressions/*/*/*') if path.is_file()}


def collect(directories, saved=frozenset()):
    """Returns the findings under directories whose input is not a saved one, as (target name, what it threw, where,
    input file name)."""
    found = []
    for directory in directories:
        for path in sorted(Path(directory).rglob('*')):
            if not path.is_file() or not path.name.startswith(FINDING_PREFIXES) or path.suffix == '.summary':
                continue
            if saved and hashlib.sha1(path.read_bytes()).hexdigest() in saved:
                continue
            slug = next((match for match in (re.fullmatch(r'(?:crashes-)?smalt_(\w+?)_(\w+?)_(\w+)', part)
                                             for part in reversed(path.parts)) if match), None)
            name = f'{slug.group(1)}:{slug.group(2)}.{slug.group(3)}' if slug else 'unknown target'
            thrown, where = failure(path)
            found.append((name, plain(thrown), plain(where), plain(path.name)))
    return found


def summarize(directories, level, title, saved=frozenset()):
    found = collect(directories, saved)
    page = os.environ.get('GITHUB_STEP_SUMMARY')
    lines = structured_lines(directories)
    lines += [path.read_text(encoding='utf-8') for directory in directories
              for path in sorted(Path(directory).glob('sampling.txt'))]
    if lines:
        print('\n'.join(lines))
        if page:
            with open(page, 'a', encoding='utf-8') as out:
                out.write('\n'.join(lines) + '\n')
    if not found:
        print('no findings')
        return
    lines = [f'### {title}: {len(found)}', '', '| Target | Threw | At | Input |', '|---|---|---|---|']
    lines += ['| ' + ' | '.join(f'`{cell}`' if cell else '' for cell in row) + ' |' for row in found]
    lines += ['', 'The inputs are in the artifacts of the run; `python tools/fuzz/fuzz.py reproduce TARGET INPUT` runs one'
              ' (tools/fuzz/README.md, Reproducing and saving a finding).', '']
    print('\n'.join(lines))
    if page:
        with open(page, 'a', encoding='utf-8') as out:
            out.write('\n'.join(lines) + '\n')
        for name, thrown, where, _ in found:
            message = f'{name}: {thrown}' + (f' at {where}' if where else '')
            print(f'::{level} title=Fuzzing finding::' + message.replace('%', '%25'))


def by_name(targets, name):
    matches = [t for t in targets if t.name == name or t.slug == name]
    if not matches:
        sys.exit(f'unknown target {name}; see "fuzz.py list"')
    return matches[0]


def package(targets, out):
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    jdk = out / 'jdk'
    if not jdk.is_dir():
        home = os.environ.get('JAVA_HOME')
        if not home:
            sys.exit('JAVA_HOME must name the Java 26 JDK to bundle')
        shutil.copytree(home, jdk, symlinks=True)
    lib = out / 'lib'
    jars = lib / 'jars'
    jars.mkdir(parents=True, exist_ok=True)
    paths = {}
    for module in sorted({t.module for t in targets}):
        entries = []
        for entry in classpath(module):
            if entry.is_dir():
                relative = entry.relative_to(ROOT)
                destination = lib / relative
                if not destination.is_dir():
                    # Jazzer adds a <Class>Inputs directory it finds on the class path to every run, which would
                    # break the fixed-run checks of ClusterFuzzLite; the seeds go into the seed corpus zips instead
                    shutil.copytree(entry, destination, ignore=shutil.ignore_patterns('*Inputs', 'fuzz-regressions'))
                entries.append(relative)
            elif entry.is_file():
                destination = jars / entry.name
                if not destination.exists():
                    shutil.copyfile(entry, destination)
                entries.append(Path('jars') / entry.name)
        paths[module] = ':'.join('$this_dir/lib/' + str(entry).replace(os.sep, '/') for entry in entries)
    for target in targets:
        launcher = out / target.slug
        flags = ' '.join(JVM_FLAGS)
        launcher.write_text(f'''#!/bin/bash
# LLVMFuzzerTestOneInput for fuzzer detection.
# Fuzzes {target.name} with Jazzer on the bundled JDK (tools/fuzz/fuzz.py package).
this_dir=$(dirname "$0")
if [[ "$@" =~ (^| )-runs=[0-9]+($| ) ]]; then memory=1536; else memory=2048; fi
exec "$this_dir/jdk/bin/java" {flags} -Xmx${{memory}}m -cp "{paths[target.module]}" {DRIVER} \\
  --target_class={target.qualified} --target_method={target.method} '{INSTRUMENT}' -max_len={target.max_len} "$@"
''', newline='\n')
        launcher.chmod(0o755)
        seeds = [path for directory in corpus_dirs(target)[1:] for path in sorted(directory.iterdir())
                 if path.is_file()]
        with zipfile.ZipFile(out / f'{target.slug}_seed_corpus.zip', 'w', zipfile.ZIP_DEFLATED) as archive:
            for index, seed in enumerate(seeds):
                archive.write(seed, f'{index:04d}-{seed.name}')
        if target.framed:
            (out / f'{target.slug}.dict').write_text(MARKER_DICTIONARY, newline='\n')
    print(f'packaged {len(targets)} targets into {out}')


def main():
    signal.signal(signal.SIGTERM, stop_all)
    signal.signal(signal.SIGINT, stop_all)
    # a finding may hold any character, which a console or a file of another code page has no place for
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, 'reconfigure'):
            stream.reconfigure(errors='backslashreplace')
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    p = commands.add_parser('list')
    p.add_argument('--select')
    p = commands.add_parser('build')
    p.add_argument('--online', action='store_true')
    p.add_argument('--select')
    p = commands.add_parser('seeds')
    p.add_argument('--select')
    p = commands.add_parser('vectors')
    p.add_argument('--out', required=True)
    p.add_argument('--select')
    for name in ('run', 'budget'):
        p = commands.add_parser(name)
        if name == 'run':
            p.add_argument('target')
        else:
            p.add_argument('--select')
        p.add_argument('--time', type=int, default=60 if name == 'run' else 30,
                       help='seconds of fuzzing, counted from the end of the replay of the corpus')
        p.add_argument('--timeout', type=int, default=DEFAULT_TIMEOUT, help='seconds one input may take')
        p.add_argument('--memory', type=int, default=1536, help='JVM heap in MiB')
        p.add_argument('--no-build', action='store_true')
        p.add_argument('--no-seeds', action='store_true')
        p.add_argument('--keep-going', type=int, default=1, metavar='N',
                       help='go on after a finding until N with different stack traces are found')
        p.add_argument('--jobs', type=int, default=1, help='targets fuzzed at the same time, each on a core of its own')
        p.add_argument('--report', metavar='FILE', help='write the measurements of each target as a table')
        p.add_argument('--usual', metavar='FILE', help='the times.tsv of the last corpus: a target whose coverage does not'
                                                       ' grow passes only if it is what it was')
        p.add_argument('--no-shrink', action='store_true', help='leave the findings of structured targets as they are')
        p.add_argument('--prune', action='store_true',
                       help='keep only the inputs that add coverage in the corpus of each target, after its fuzzing')
        p.add_argument('--online', action='store_true')
    p = commands.add_parser('reproduce')
    p.add_argument('target')
    p.add_argument('files', nargs='+')
    p = commands.add_parser('describe')
    p.add_argument('file')
    p = commands.add_parser('minimize')
    p.add_argument('target')
    p.add_argument('file')
    p.add_argument('--time', type=int, default=120)
    p = commands.add_parser('save')
    p.add_argument('target')
    p.add_argument('file')
    p.add_argument('--name')
    p = commands.add_parser('summary')
    p.add_argument('directories', nargs='+')
    p.add_argument('--level', choices=['error', 'warning'], default='error')
    p.add_argument('--title', default='Fuzzing findings')
    p.add_argument('--unsaved', action='store_true')
    p = commands.add_parser('batch')
    p.add_argument('list')
    p.add_argument('--out', default=str(WORK / 'batch.jsonl'))
    p.add_argument('--time', type=int, default=600)
    p.add_argument('--control')
    p.add_argument('--planted', action='append', default=[])
    p.add_argument('--classes', action='append', default=[])
    p.add_argument('--may-miss', action='append', default=[])
    p.add_argument('--known', action='store_true')
    p.add_argument('--jobs', type=int, default=1, help='processes that share the list')
    p.add_argument('--saved', action='store_true', help='run the saved descriptions of media too')
    p.add_argument('--expect', action='store_true', help='compare the failures of each description with '
                   'structured-failures.tsv.gz, those of the unchanged Smalt: also a known bug is new where it was not')
    p.add_argument('--save-expected', action='store_true', help='with --expect: take the failures as they are now')
    p.add_argument('--table', metavar='PAGE', help='the list is the whole one: judge what it compared, and write the table')
    p = commands.add_parser('table')
    p.add_argument('results', nargs='+', help='the --out files of the parts of the list')
    p.add_argument('--page', metavar='PAGE')
    p.add_argument('--save', action='store_true', help='take the cells as they are now for what every run has to compare')
    p.add_argument('--smaller', action='store_true', help='with --save: also where cells go, which are printed')
    p = commands.add_parser('package')
    p.add_argument('--out', required=True)
    p.add_argument('--select')
    p.add_argument('--no-build', action='store_true')
    p.add_argument('--online', action='store_true')
    args = parser.parse_args()
    if getattr(args, 'no_shrink', False):
        globals()['SHRINK_TOTAL'] = 0
    if args.command == 'summary':
        summarize(args.directories, args.level, plain(args.title), saved_inputs() if args.unsaved else frozenset())
        return

    if args.command == 'describe':
        WORK.mkdir(parents=True, exist_ok=True)
        result = structured_tool(['run', Path(args.file).resolve()], WORK)
        print(result.stdout)
        # an input nothing looked at has not run
        sys.exit(result.returncode or int('\n# HOLLOW ' in result.stdout))

    if args.command == 'batch':
        sys.exit(batch(args))

    if args.command == 'table':
        planned = [text for file in args.results for text in batch_results(file)[0]]
        absent = set(planned) - {text for file in args.results for text in batch_results(file)[1]}
        absent |= set(whole_list()) - set(planned)
        if absent:
            sys.exit(f'the results lack {len(absent)} descriptions, for example {min(absent)}')
        problems = compared(args.results, args.page, args.save, args.smaller)
        print('\n'.join(problems))
        sys.exit(bool(problems))

    targets = discover()
    if args.command == 'list':
        for target in select(targets, args.select, True):
            print(target.name + ('  (packets)' if target.framed else ''))
    elif args.command == 'build':
        build(sorted({t.module for t in select(targets, args.select)}), args.online)
    elif args.command == 'seeds':
        gather_seeds(select(targets, args.select))
    elif args.command == 'vectors':
        export_vectors(select(targets, args.select), args.out)
    elif args.command in ('run', 'budget'):
        chosen = [by_name(targets, args.target)] if args.command == 'run' else select(targets, args.select, True)
        if not args.no_build:
            build(sorted({t.module for t in chosen} | {'core'}), args.online)
        if not args.no_seeds:
            gather_seeds(chosen)
        results = []
        usual = usual_coverage(args.usual)
        with concurrent.futures.ThreadPoolExecutor(args.jobs) as pool:
            def work(target):
                result = fuzz(target, args.time, args.timeout, args.memory, args.keep_going)
                if target.name in usual:
                    result['usual'] = usual[target.name]
                result['prune'] = prune(target, args.timeout, args.memory) if args.prune else 0.0
                return result
            running = [pool.submit(work, target) for target in chosen]
            for finished in concurrent.futures.as_completed(running):
                report(finished.result())
                results.append(finished.result())
                if args.report:
                    write_report(results, args.report)
        failed = [r for r in results if status(r)]
        print('\n'.join(structured_lines([r['target'].work for r in results if r['target'].structured])))
        print(f'{len(results) - len(failed)} of {len(results)} targets found nothing')
        reduced = sampling_line(chosen)
        if reduced:
            print(reduced)
            if args.report:
                Path(args.report).with_name('sampling.txt').write_text(reduced + '\n', encoding='utf-8')
        for name, reason in unapproved():
            print(f'accepted without the approval of the owner: {name}: {reason}')
        sys.exit(1 if failed else 0)
    elif args.command == 'reproduce':
        target = by_name(targets, args.target)
        target.work.mkdir(parents=True, exist_ok=True)
        absent = [file for file in args.files if not Path(file).is_file()]
        if absent:
            sys.exit(f'no such input: {", ".join(absent)}')
        result = subprocess.run(command(target, [str(Path(f).resolve()) for f in args.files]),
                                cwd=target.work if target.structured else None, env=environment(()),
                                stderr=subprocess.PIPE, text=True,
                                encoding='utf-8', errors='replace')
        print(result.stderr, end='', file=sys.stderr)
        # libFuzzer names each input it has run, and stops at the first that fails
        ran = len(re.findall(r'^Executed .* in \d+ ms', result.stderr, re.M))
        print(f'planned {len(args.files)}, run to the end {ran}')
        sys.exit(result.returncode or (0 if ran == len(args.files) else 1))
    elif args.command == 'minimize':
        target = by_name(targets, args.target)
        if target.structured:
            # libFuzzer cuts bytes, which makes another description, not a smaller one
            shrink(target, [Path(args.file).resolve()])
            print((target.work / 'shrink.log').read_text(encoding='utf-8'))
            return
        output = target.work / 'minimized'
        output.mkdir(parents=True, exist_ok=True)
        result = subprocess.run(command(target, ['-minimize_crash=1', f'-max_total_time={args.time}',
                                                 f'-exact_artifact_path={output / Path(args.file).name}',
                                                 str(Path(args.file).resolve())]))
        print(f'minimized input: {output / Path(args.file).name}')
        sys.exit(0 if result.returncode in (0, 1) else result.returncode)
    elif args.command == 'save':
        target = by_name(targets, args.target)
        target.regressions.mkdir(parents=True, exist_ok=True)
        destination = target.regressions / (args.name or Path(args.file).name)
        shutil.copyfile(args.file, destination)
        print(f'saved {destination}')
    elif args.command == 'package':
        chosen = select(targets, args.select)
        if not args.no_build:
            build(sorted({t.module for t in chosen} | {'core'}), args.online)
        package(chosen, args.out)


if __name__ == '__main__':
    main()

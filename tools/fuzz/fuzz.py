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
  summary DIR... [--unsaved]           names the findings under directories of a fuzzing run (target, exception,
                                       input) as a table, and in a GitHub workflow also on the page of the run;
                                       --unsaved leaves out the inputs saved under fuzz-regressions
  package --out DIR [--select SPEC]    lays the targets out for ClusterFuzzLite: a JDK, the class paths, one
                                       launcher per target, seed corpus zips and dictionaries

SPEC is a comma-separated list of modules, module:Class, module:Class.method or shard=K/N (every Nth
target, starting at the Kth); a file name starting with @ reads the list from that file. Maven and the JDK
come from PATH and JAVA_HOME (Java 26).
"""
import argparse
import concurrent.futures
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tarfile
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORK = ROOT / 'target' / 'fuzz'
MODULES = ['core', 'image', 'audio', 'video', 'mpeg', 'capture', 'desktop']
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


def select(targets, spec):
    if not spec:
        return targets
    if spec.startswith('@'):
        spec = ','.join(line.strip() for line in Path(spec[1:]).read_text().splitlines()
                        if line.strip() and not line.startswith('#'))
    chosen = []
    for item in [part.strip() for part in spec.split(',') if part.strip()]:
        shard = re.fullmatch(r'shard=(\d+)/(\d+)', item)
        if shard:
            k, n = int(shard.group(1)), int(shard.group(2))
            matches = [t for i, t in enumerate(targets) if i % n == k % n]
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
    return ([java_binary or java()] + JVM_FLAGS + [f'-Xmx{memory}m', '-cp', cp, DRIVER,
            f'--target_class={target.qualified}', f'--target_method={target.method}', INSTRUMENT] + arguments)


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
    for extra in (target.inputs, target.regressions, target.work / 'seeds'):
        if extra.is_dir() and any(extra.iterdir()):
            dirs.append(extra)
    return dirs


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
    longest = MAX_REPLAY_SECONDS + seconds + timeout + STOP_GRACE_SECONDS
    arguments = [str(path) for path in corpus_dirs(target)] + [
        f'-max_len={target.max_len}', f'-max_total_time={longest}', f'-stop_file={stop}',
        f'-timeout={timeout}', f'-rss_limit_mb={memory + 1024}', f'-artifact_prefix={findings}{os.sep}', '-print_final_stats=1', f'--keep_going={keep_going}']
    if target.framed:
        dictionary = target.work / 'marker.dict'
        dictionary.write_text(MARKER_DICTIONARY)
        arguments.append(f'-dict={dictionary}')
    log = target.work / 'fuzz.log'
    started = time.monotonic()
    replaying = fuzzing = None
    problem = ''
    with open(log, 'w', encoding='utf-8', errors='replace') as out:
        process = subprocess.Popen(command(target, arguments, memory), stdout=out, stderr=subprocess.STDOUT)
        progress = Progress(log)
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
                process.kill()
                process.wait()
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
    return {'target': target, 'code': process.returncode, 'problem': problem, 'log': log,
            'findings': [path for path in created if path.name.startswith(FINDING_PREFIXES)],
            'slow': [path for path in created if path.name.startswith('slow-unit-')],
            'corpus_files': len(inputs), 'corpus_bytes': sum(inputs), 'largest': max(inputs, default=0),
            'startup': (replaying or ended) - started,
            'replay': (fuzzing or ended) - replaying if replaying else 0.0,
            'fuzzing': fuzzed, **measure(text)}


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
    if result['new'] <= 0:
        # a run that only replays its corpus has not fuzzed: it must not look like one that found nothing
        return 'no new input tried'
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


MEASURES = ['startup', 'replay', 'fuzzing', 'corpus_files', 'corpus_bytes', 'largest', 'replayed', 'new', 'added',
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
    if not found:
        print('no findings')
        return
    lines = [f'### {title}: {len(found)}', '', '| Target | Threw | At | Input |', '|---|---|---|---|']
    lines += ['| ' + ' | '.join(f'`{cell}`' if cell else '' for cell in row) + ' |' for row in found]
    lines += ['', 'The inputs are in the artifacts of the run; `python tools/fuzz/fuzz.py reproduce TARGET INPUT` runs one'
              ' (tools/fuzz/README.md, Reproducing and saving a finding).', '']
    print('\n'.join(lines))
    page = os.environ.get('GITHUB_STEP_SUMMARY')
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
        p.add_argument('--online', action='store_true')
    p = commands.add_parser('reproduce')
    p.add_argument('target')
    p.add_argument('files', nargs='+')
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
    p = commands.add_parser('package')
    p.add_argument('--out', required=True)
    p.add_argument('--select')
    p.add_argument('--no-build', action='store_true')
    p.add_argument('--online', action='store_true')
    args = parser.parse_args()
    if args.command == 'summary':
        summarize(args.directories, args.level, plain(args.title), saved_inputs() if args.unsaved else frozenset())
        return

    targets = discover()
    if args.command == 'list':
        for target in select(targets, args.select):
            print(target.name + ('  (packets)' if target.framed else ''))
    elif args.command == 'build':
        build(sorted({t.module for t in select(targets, args.select)}), args.online)
    elif args.command == 'seeds':
        gather_seeds(select(targets, args.select))
    elif args.command == 'vectors':
        export_vectors(select(targets, args.select), args.out)
    elif args.command in ('run', 'budget'):
        chosen = [by_name(targets, args.target)] if args.command == 'run' else select(targets, args.select)
        if not args.no_build:
            build(sorted({t.module for t in chosen} | {'core'}), args.online)
        if not args.no_seeds:
            gather_seeds(chosen)
        results = []
        with concurrent.futures.ThreadPoolExecutor(args.jobs) as pool:
            running = [pool.submit(fuzz, target, args.time, args.timeout, args.memory, args.keep_going)
                       for target in chosen]
            for finished in concurrent.futures.as_completed(running):
                report(finished.result())
                results.append(finished.result())
                if args.report:
                    write_report(results, args.report)
        failed = [r for r in results if status(r)]
        print(f'{len(results) - len(failed)} of {len(results)} targets found nothing')
        for name, reason in unapproved():
            print(f'accepted without the approval of the owner: {name}: {reason}')
        sys.exit(1 if failed else 0)
    elif args.command == 'reproduce':
        target = by_name(targets, args.target)
        result = subprocess.run(command(target, [str(Path(f).resolve()) for f in args.files]))
        sys.exit(result.returncode)
    elif args.command == 'minimize':
        target = by_name(targets, args.target)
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

#!/usr/bin/env python3
"""Measures four still image rows of the README's Performance section against FFmpeg, in one job.

    python tools/bench/bench.py classpath --modules image      # build Smalt and write image's benchmark class path
    python tools/readme/stillimage_bench.py --out target/stillimage [--rounds 7] [--threads N] [--ffmpeg PATH]
        [--java PATH] [--testdata DIR] [--warmup-scale 1.0] [--iterations 5] [--iteration-time 2]
        [--rows IDS] [--summary FILE]

The rows: lossy WebP encode of a 12 MP photo (q75, method 4), lossless WebP encode of a 2.5 MP photo, PNG encode of
the 12 MP photo (zlib level 6, adaptive filters) and PNG decode of it, each against FFmpeg (libwebp, and FFmpeg's
own PNG coder over zlib). Every row runs with every thread of the machine (--threads, by default the CPUs this
process may use), the figure the README publishes, and with one thread, a cross-check against the desktop's
single-threaded ratios that is reported, not published.

The inputs come from one photo of the hosted test data, skia-image-iphone_13_pro.jpeg (an iPhone 13 Pro photo,
3024x4032), checked against its row of tools/testdata/vectors.tsv and never modified: the benchmark's own ffmpeg
decodes it with bit-exact settings and turns it into photo12 (4032x3024, the portrait photo turned on its side)
and photo2 (1920x1280: scaled to 1920x1440 with Lanczos and cropped to the middle), each as raw RGB, which the
FFmpeg encodes read, and as a PNG written by FFmpeg with mixed filters, which Smalt decodes for its encodes and
both decoders decode. The summary lists the SHA-256 of each, so that runs on other machines or builds can be told
apart.

A round times every case, Smalt and FFmpeg one after the other, alternating which goes first from case to case and
from round to round, so that drift of a shared runner hits both sides alike; each side's figure is the median of
the rounds, and the ratio is Smalt's median over FFmpeg's (lower is better).

- Smalt: one JMH fork of image's StillImageBenchmark per case and round, with -Dsmalt.threads, the Vector API
  (--add-modules jdk.incubator.vector, -Dsmalt.simd=true; on Windows also -XX:UseAVX=2 -XX:MaxVectorSize=16, as
  CLAUDE.md requires there) and the parallel collector of the desktop measurements; warm-up and measured
  iterations of --iteration-time seconds, each at least one whole image; the round's figure is the median of the
  measured iterations.
- FFmpeg: two runs per case and round with -benchmark, one image and FRAMES images (the input looped), in
  alternating order; the round's figure is (rtime(FRAMES) - rtime(1)) / (FRAMES - 1), which leaves out process
  start, probing and codec set-up. Encoders read raw RGB and write to the null muxer; the decoder writes decoded
  frames to the null muxer, unconverted. -threads N -thread_type slice (and -filter_threads N) bound FFmpeg to the
  same thread count as Smalt; slice threads time one image at a time where frame threads would overlap images.
  How much FFmpeg itself gains from the threads shows in its 1-thread and all-threads times.

A case whose JMH run cannot take JMH's lock (jmh.lock in the temporary directory: another JMH run on the machine)
fails and is reported; the other cases go on.

Output in --out: stillimage.tsv (the medians and ratios), stillimage.md (the summary: CPU model, logical CPUs,
FFmpeg version and its libwebp and zlib versions, JDK, inputs, results), rounds.json (every measurement, rewritten
after each case) and the JMH logs. --summary appends stillimage.md to a file such as $GITHUB_STEP_SUMMARY.

Exit status: 0 when every case ran, 1 when a measurement failed, 2 for a usage or setup error.
"""
import argparse
import hashlib
import importlib.util
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, '..', '..'))
VECTORS = os.path.join(ROOT, 'tools', 'testdata', 'vectors.tsv')
PERFORMANCE = os.path.join(HERE, 'performance.tsv')


def load_bench():
    """Returns tools/bench/bench.py as a module, for its class path and JVM helpers."""
    spec = importlib.util.spec_from_file_location('bench', os.path.join(ROOT, 'tools', 'bench', 'bench.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


bench = load_bench()

SOURCE = 'skia-image-iphone_13_pro.jpeg'
# name: (width, height)
IMAGES = {'photo12': (4032, 3024), 'photo2': (1920, 1280)}
SWS = 'accurate_rnd+full_chroma_int+bitexact'


class Row:
    """A workload: the benchmark method, its input, FFmpeg's codec options (None: PNG decode), the images of FFmpeg's
    long run, and the warm-up iterations a fork needs (at the desktop's 2 s per iteration)."""

    def __init__(self, row_id, label, method, image, ffmpeg, frames, warmup):
        self.id = row_id
        self.label = label
        self.method = method
        self.image = image
        self.ffmpeg = ffmpeg
        self.frames = frames
        self.warmup = warmup


# The labels are those of performance.tsv without the thread count; the settings those of the desktop rows.
ROWS = [
    Row('webp-lossy-12mp', 'Lossy WebP encode, 12 MP (q75, method 4)', 'webpLossy', 'photo12',
        ['-c:v', 'libwebp', '-quality', '75', '-compression_level', '4'], 5, 15),
    Row('webp-lossless-2.5mp', 'Lossless WebP encode, 2.5 MP', 'webpLossless', 'photo2',
        ['-c:v', 'libwebp', '-lossless', '1', '-quality', '75', '-compression_level', '4'], 5, 40),
    Row('png-encode-12mp', 'PNG encode, 12 MP (zlib level 6)', 'pngEncode', 'photo12',
        ['-c:v', 'png', '-pred', 'mixed', '-compression_level', '6'], 3, 10),
    Row('png-decode-12mp', 'PNG decode, 12 MP', 'pngDecode', 'photo12', None, 15, 10),
]


class Failure(Exception):
    """Signals a measurement that did not complete (exit status 1)."""


class SetupError(Exception):
    """Signals a usage or setup error (exit status 2)."""


def log(message):
    print('[stillimage] ' + message, file=sys.stderr, flush=True)


def median(values):
    return bench.median(values)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as handle:
        for block in iter(lambda: handle.read(1 << 20), b''):
            digest.update(block)
    return digest.hexdigest()


def usable_cpus():
    try:
        return len(os.sched_getaffinity(0))
    except AttributeError:
        return os.cpu_count() or 1


def run(command, timeout, log_file=None):
    """Runs command and returns its exit status and its standard error (its output too when log_file is None)."""
    if log_file:
        with open(log_file, 'w', encoding='utf-8') as out:
            process = subprocess.run(command, stdout=out, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                                     timeout=timeout)
        with open(log_file, encoding='utf-8', errors='replace') as handle:
            return process.returncode, handle.read()
    process = subprocess.run(command, capture_output=True, stdin=subprocess.DEVNULL, timeout=timeout)
    text = (process.stdout + process.stderr).decode('utf-8', 'replace')
    return process.returncode, text.replace('\r', '\n')


# ---------------------------------------------------------------- inputs

def source_photo(testdata):
    """Returns the path of the source photo, checked against its row of vectors.tsv."""
    expected = None
    with open(VECTORS, encoding='utf-8') as handle:
        for line in handle:
            fields = line.rstrip('\r\n').split('\t')
            if len(fields) >= 4 and fields[1] == SOURCE:
                expected = fields[3]
    if expected is None:
        raise SetupError('%s has no row for %s' % (VECTORS, SOURCE))
    path = os.path.join(testdata, 'vectors', SOURCE)
    if not os.path.isfile(path):
        raise SetupError('%s is missing: pull the images area of the hosted test data (tools/testdata/README.md)'
                         % path)
    if sha256(path) != expected:
        raise SetupError('%s does not match its SHA-256 in vectors.tsv' % path)
    return path


def make_inputs(ffmpeg, testdata, directory):
    """Writes photo12 and photo2 as raw RGB and PNG into directory and returns {file name: SHA-256}."""
    os.makedirs(directory, exist_ok=True)
    source = source_photo(testdata)
    base = [ffmpeg, '-hide_banner', '-nostdin', '-v', 'error', '-y']
    w12, h12 = IMAGES['photo12']
    w2, h2 = IMAGES['photo2']
    raw12 = ['-f', 'rawvideo', '-pix_fmt', 'rgb24', '-s', '%dx%d' % (w12, h12)]
    steps = [
        ('photo12.rgb', ['-noautorotate', '-flags', '+bitexact', '-i', source, '-frames:v', '1',
                         '-vf', 'scale=flags=%s,format=rgb24,transpose=clock' % SWS,
                         '-f', 'rawvideo', '-pix_fmt', 'rgb24']),
        # scaled to the width of photo2 at photo12's aspect ratio (1920x1440), then cropped to the middle
        ('photo2.rgb', raw12 + ['-i', os.path.join(directory, 'photo12.rgb'), '-frames:v', '1',
                                '-vf', 'scale=%d:%d:flags=lanczos+%s,crop=%d:%d' % (w2, w2 * h12 // w12, SWS, w2, h2),
                                '-f', 'rawvideo', '-pix_fmt', 'rgb24']),
    ]
    for name in IMAGES:
        width, height = IMAGES[name]
        steps.append((name + '.png', ['-f', 'rawvideo', '-pix_fmt', 'rgb24', '-s', '%dx%d' % (width, height),
                                      '-i', os.path.join(directory, name + '.rgb'), '-frames:v', '1',
                                      '-c:v', 'png', '-pred', 'mixed', '-compression_level', '6',
                                      '-f', 'image2', '-update', '1']))
    hashes = {}
    for name, arguments in steps:
        target = os.path.join(directory, name)
        status, text = run(base + arguments + [target], timeout=600)
        if status != 0 or not os.path.isfile(target):
            raise SetupError('ffmpeg could not write %s:\n%s' % (name, text[-2000:]))
        hashes[name] = sha256(target)
    for name, (width, height) in IMAGES.items():
        size = os.path.getsize(os.path.join(directory, name + '.rgb'))
        if size != width * height * 3:
            raise SetupError('%s.rgb has %d bytes, not %d' % (name, size, width * height * 3))
    return hashes


# ---------------------------------------------------------------- Smalt

def jvm_options(threads):
    """Returns the options of a benchmark fork."""
    options = ['--add-modules', 'jdk.incubator.vector', '-Dsmalt.simd=true', '-Dsmalt.threads=%d' % threads,
               '-Xms2g', '-Xmx2g', '-XX:+UseParallelGC']
    if os.name == 'nt':
        # JDK-8365196: CLAUDE.md, Rules, "Vector API behind scalar twins"
        options += ['-XX:UseAVX=2', '-XX:MaxVectorSize=16']
    return options


def smalt_once(settings, row, threads, stem):
    """Runs one JMH fork of row's benchmark and returns the median of its measured iterations, in ms per image."""
    result = stem + '.json'
    if os.path.exists(result):
        os.remove(result)
    warmup = max(1, round(row.warmup * settings.warmup_scale))
    command = list(settings.java) + ['-Xmx256m', '-cp', settings.classpath, 'org.openjdk.jmh.Main',
                                     r'\.StillImageBenchmark\.%s$' % row.method,
                                     '-f', '1', '-foe', 'true',
                                     '-wi', str(warmup), '-w', '%ds' % settings.iteration_time,
                                     '-i', str(settings.iterations), '-r', '%ds' % settings.iteration_time,
                                     '-tu', 'ms', '-bm', 'avgt',
                                     '-jvmArgs', ' '.join(jvm_options(threads)),
                                     '-p', 'file=' + os.path.join(settings.inputs, row.image + '.png'),
                                     '-rf', 'json', '-rff', result]
    try:
        status, text = run(command, timeout=3600, log_file=stem + '.log')
    except subprocess.TimeoutExpired:
        raise Failure('%s at %d threads: JMH timed out (log %s.log)' % (row.id, threads, stem))
    if status != 0 or not os.path.isfile(result):
        raise Failure('%s at %d threads: JMH exited with status %d (log %s.log):\n%s'
                      % (row.id, threads, status, stem, text[-3000:]))
    with open(result, encoding='utf-8') as handle:
        data = json.load(handle)
    scores = [value for fork in data[0]['primaryMetric']['rawData'] for value in fork]
    return median(scores), scores


# ---------------------------------------------------------------- FFmpeg

def ffmpeg_command(settings, row, threads, frames):
    """Returns the FFmpeg command that codes frames images of row's input with threads threads."""
    command = [settings.ffmpeg, '-hide_banner', '-nostdin', '-benchmark', '-filter_threads', str(threads)]
    codec_threads = ['-threads', str(threads)] + (['-thread_type', 'slice'] if threads > 1 else [])
    if row.ffmpeg is None:
        png = os.path.join(settings.inputs, row.image + '.png')
        return command + codec_threads + ['-c:v', 'png', '-loop', '1', '-i', png, '-frames:v', str(frames),
                                          '-f', 'null', '-']
    width, height = IMAGES[row.image]
    raw = os.path.join(settings.inputs, row.image + '.rgb')
    loop = ['-stream_loop', str(frames - 1)] if frames > 1 else []
    return (command + loop + ['-f', 'rawvideo', '-pix_fmt', 'rgb24', '-s', '%dx%d' % (width, height), '-i', raw]
            + codec_threads + row.ffmpeg + ['-frames:v', str(frames), '-f', 'null', '-'])


def ffmpeg_time(command, frames):
    """Runs an FFmpeg command and returns its wall time in ms, checking that it coded frames images."""
    try:
        status, text = run(command, timeout=1800)
    except subprocess.TimeoutExpired:
        raise Failure('ffmpeg timed out: %s' % ' '.join(command))
    match = re.findall(r'rtime=([0-9.]+)s', text)
    counts = re.findall(r'frame=\s*(\d+)', text)
    if status != 0 or not match:
        raise Failure('ffmpeg exited with status %d: %s\n%s' % (status, ' '.join(command), text[-2000:]))
    if counts and int(counts[-1]) != frames:
        raise Failure('ffmpeg coded %s images, not %d: %s' % (counts[-1], frames, ' '.join(command)))
    return float(match[-1]) * 1000


def ffmpeg_once(settings, row, threads, long_first):
    """Times row's FFmpeg case once and returns ms per image, the long run's and the short run's times."""
    long_command = ffmpeg_command(settings, row, threads, row.frames)
    short_command = ffmpeg_command(settings, row, threads, 1)
    if long_first:
        long_ms = ffmpeg_time(long_command, row.frames)
        short_ms = ffmpeg_time(short_command, 1)
    else:
        short_ms = ffmpeg_time(short_command, 1)
        long_ms = ffmpeg_time(long_command, row.frames)
    return (long_ms - short_ms) / (row.frames - 1), long_ms, short_ms


# ---------------------------------------------------------------- environment

def cpu_model():
    try:
        with open('/proc/cpuinfo', encoding='utf-8') as handle:
            for line in handle:
                if line.startswith('model name'):
                    return line.split(':', 1)[1].strip()
    except OSError:
        pass
    return platform.processor() or platform.machine()


def java_version(java):
    try:
        text = subprocess.run(list(java) + ['-version'], capture_output=True, text=True, timeout=60).stderr
    except (OSError, subprocess.SubprocessError):
        return 'unknown'
    return '; '.join(line.strip() for line in text.strip().splitlines()) or 'unknown'


def ffmpeg_details(ffmpeg):
    """Returns FFmpeg's version line and the versions its build recorded (versions.tsv next to its bin directory:
    tools/readme/ffmpeg-7.1.sh writes it), or an empty map."""
    status, text = run([ffmpeg, '-hide_banner', '-version'], timeout=60)
    if status != 0:
        raise SetupError('%s does not run:\n%s' % (ffmpeg, text[-1000:]))
    version = text.strip().splitlines()[0]
    status, encoders = run([ffmpeg, '-hide_banner', '-encoders'], timeout=60)
    if not re.search(r'^\s*V\S*\s+libwebp\s', encoders, re.M):
        raise SetupError('%s has no libwebp encoder' % ffmpeg)
    recorded = {}
    resolved = shutil.which(ffmpeg) or ffmpeg
    listing = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(resolved))), 'versions.tsv')
    if os.path.isfile(listing):
        with open(listing, encoding='utf-8') as handle:
            for line in handle:
                fields = line.rstrip('\r\n').split('\t', 1)
                if len(fields) == 2:
                    recorded[fields[0]] = fields[1]
    return version, recorded


def desktop_figures():
    """Returns performance.tsv's shown figure by workload label."""
    figures = {}
    with open(PERFORMANCE, encoding='utf-8') as handle:
        for line in handle:
            fields = line.rstrip('\r\n').split('\t')
            if line.startswith('#') or len(fields) < 6:
                continue
            figures[fields[1]] = fields[5]
    return figures


def desktop_figure(figures, row, threads):
    if threads == 1:
        return figures.get(row.label + ', 1 thread', '-')
    for label, shown in figures.items():
        if label.startswith(row.label + ', ') and not label.endswith(', 1 thread'):
            return '%s (%s)' % (shown, label[len(row.label) + 2:])
    return '-'


# ---------------------------------------------------------------- report

def summarize(rows, counts, records):
    """Returns one result per case: the medians, the ratio and the range of the per-round ratios."""
    results = []
    for row in rows:
        for threads in counts:
            mine = [r for r in records if r['row'] == row.id and r['threads'] == threads]
            if not mine:
                continue
            smalt = median([r['smalt_ms'] for r in mine])
            ffmpeg = median([r['ffmpeg_ms'] for r in mine])
            per_round = [r['smalt_ms'] / r['ffmpeg_ms'] for r in mine if r['ffmpeg_ms'] > 0]
            results.append({'row': row, 'threads': threads, 'rounds': len(mine), 'smalt_ms': smalt,
                            'ffmpeg_ms': ffmpeg, 'ratio': smalt / ffmpeg if ffmpeg > 0 else float('nan'),
                            'low': min(per_round) if per_round else float('nan'),
                            'high': max(per_round) if per_round else float('nan')})
    return results


def write_tsv(path, results, all_threads, figures):
    with open(path, 'w', encoding='utf-8', newline='\n') as out:
        out.write('id\tworkload\tthreads\tpublished\trounds\tsmalt_ms\tffmpeg_ms\tratio\tround_ratio_low\t'
                  'round_ratio_high\tdesktop\n')
        for result in results:
            row, threads = result['row'], result['threads']
            out.write('%s\t%s\t%d\t%s\t%d\t%.1f\t%.1f\t%.3f\t%.3f\t%.3f\t%s\n' % (
                row.id, row.label, threads, 'yes' if threads == all_threads else 'no', result['rounds'],
                result['smalt_ms'], result['ffmpeg_ms'], result['ratio'], result['low'], result['high'],
                desktop_figure(figures, row, threads)))


def markdown(environment, results, all_threads, figures, settings, failures):
    lines = ['## Still images against FFmpeg on one machine', '',
             'Smalt and FFmpeg interleaved in one job, %d round(s); each figure is the median of the rounds. Ratio: '
             "Smalt's time over FFmpeg's, lower is better. The all-threads rows (%d threads) are the ones the README "
             'publishes; the 1-thread rows are a cross-check against the desktop ratios.'
             % (settings.rounds, all_threads), '',
             '| | |', '|---|---|']
    for key, value in environment:
        lines.append('| %s | %s |' % (key, value.replace('|', '\\|')))
    lines += ['', '| Workload | Threads | Smalt ms | FFmpeg ms | Ratio | Per-round ratios | Desktop | Published |',
              '|---|---:|---:|---:|---:|---|---|---|']
    for result in results:
        row, threads = result['row'], result['threads']
        lines.append('| %s | %d | %.1f | %.1f | **%.2fx** | %.2f-%.2f | %s | %s |' % (
            row.label, threads, result['smalt_ms'], result['ffmpeg_ms'], result['ratio'], result['low'],
            result['high'], desktop_figure(figures, row, threads), 'yes' if threads == all_threads else 'no'))
    if failures:
        lines += ['', '**Failed measurements:**', '']
        lines += ['- ' + failure.splitlines()[0] for failure in failures]
    lines += ['', 'Smalt: one JMH fork per case and round (%s), %d x %d s measured after the row\'s warm-up (scale '
              '%.2f), median of the iterations. FFmpeg: `-benchmark` rtime of FRAMES images minus that of one, over '
              'FRAMES - 1; `-threads N -thread_type slice -filter_threads N`. Within a round the side that goes '
              'first alternates from case to case and from round to round.'
              % (' '.join(jvm_options(all_threads)).replace('-Dsmalt.threads=%d' % all_threads, '-Dsmalt.threads=N'),
                 settings.iterations, settings.iteration_time, settings.warmup_scale), '']
    return '\n'.join(lines)


# ---------------------------------------------------------------- main

def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--out', required=True, help='the output directory')
    parser.add_argument('--rounds', type=int, default=7, help='rounds of every case (default 7)')
    parser.add_argument('--threads', type=int, default=0, help='the all-threads count (default: the usable CPUs)')
    parser.add_argument('--ffmpeg', default='ffmpeg', help='the ffmpeg executable (default ffmpeg on PATH)')
    parser.add_argument('--java', help='the java command (default: JAVA_HOME, else java on PATH)')
    parser.add_argument('--testdata', help='the hosted test data (default SMALT_TESTDATA, else ~/.smalt/testdata)')
    parser.add_argument('--warmup-scale', type=float, default=1.0, help='scales every row\'s warm-up iterations')
    parser.add_argument('--iterations', type=int, default=5, help='measured JMH iterations per fork (default 5)')
    parser.add_argument('--iteration-time', type=int, default=2, help='seconds per JMH iteration (default 2)')
    parser.add_argument('--rows', help='comma-separated row ids (default every row)')
    parser.add_argument('--summary', help='a file to append the markdown summary to')
    args = parser.parse_args(argv)
    if args.rounds < 1 or args.iterations < 1 or args.iteration_time < 1 or args.warmup_scale <= 0:
        parser.error('rounds, iterations, iteration time and warm-up scale must be positive')
    return args


def main(argv=None):
    args = parse_args(argv)
    try:
        rows = ROWS
        if args.rows:
            wanted = [value for value in args.rows.split(',') if value]
            unknown = sorted(set(wanted) - {row.id for row in ROWS})
            if unknown:
                raise SetupError('unknown rows: %s' % ', '.join(unknown))
            rows = [row for row in ROWS if row.id in wanted]
        all_threads = args.threads or usable_cpus()
        counts = sorted({all_threads, 1}, reverse=True)
        out = os.path.abspath(args.out)
        os.makedirs(os.path.join(out, 'jmh'), exist_ok=True)
        args.inputs = os.path.join(out, 'inputs')
        args.java = bench.java_command(args.java)
        args.ffmpeg = shutil.which(args.ffmpeg) or args.ffmpeg
        try:
            args.classpath = bench.classpath(ROOT, 'image')
        except bench.BenchError as error:
            raise SetupError(str(error))
        testdata = args.testdata or os.environ.get('SMALT_TESTDATA', '').strip() or os.path.join(
            os.path.expanduser('~'), '.smalt', 'testdata')
        version, recorded = ffmpeg_details(args.ffmpeg)
        log('making the inputs from %s' % SOURCE)
        hashes = make_inputs(args.ffmpeg, testdata, args.inputs)
    except SetupError as error:
        log('error: %s' % error)
        return 2

    environment = [
        ('CPU', cpu_model()),
        ('Logical CPUs (nproc)', str(usable_cpus())),
        ('All-threads count', str(all_threads)),
        ('OS', platform.platform()),
        ('JDK', java_version(args.java)),
        ('FFmpeg', version),
        ('libwebp', recorded.get('libwebp', 'not recorded by this build')),
        ('zlib', recorded.get('zlib', 'not recorded by this build')),
        ('FFmpeg compiler', recorded.get('cc', 'not recorded by this build')),
        ('Source photo', '%s (tools/testdata/vectors.tsv)' % SOURCE),
    ]
    environment += [('Input ' + name, '`%s`' % digest) for name, digest in sorted(hashes.items())]
    for key, value in environment:
        log('%s: %s' % (key, value))

    records, failures = [], []
    cases = [(row, threads) for row in rows for threads in counts]
    started = time.time()
    for number in range(args.rounds):
        for index, (row, threads) in enumerate(cases):
            smalt_first = (number + index) % 2 == 0
            stem = os.path.join(out, 'jmh', '%s-t%d-r%d' % (row.id, threads, number + 1))
            try:
                if smalt_first:
                    smalt_ms, scores = smalt_once(args, row, threads, stem)
                    ffmpeg_ms, long_ms, short_ms = ffmpeg_once(args, row, threads, number % 2 == 0)
                else:
                    ffmpeg_ms, long_ms, short_ms = ffmpeg_once(args, row, threads, number % 2 == 0)
                    smalt_ms, scores = smalt_once(args, row, threads, stem)
            except Failure as failure:
                log('error: %s' % failure)
                failures.append(str(failure))
                continue
            records.append({'round': number + 1, 'row': row.id, 'threads': threads,
                            'first': 'smalt' if smalt_first else 'ffmpeg', 'smalt_ms': smalt_ms,
                            'smalt_iterations_ms': scores, 'ffmpeg_ms': ffmpeg_ms,
                            'ffmpeg_long_ms': long_ms, 'ffmpeg_short_ms': short_ms, 'ffmpeg_frames': row.frames})
            log('round %d/%d %s t%d: Smalt %.1f ms, FFmpeg %.1f ms, ratio %.2f (%.0f s elapsed)'
                % (number + 1, args.rounds, row.id, threads, smalt_ms, ffmpeg_ms,
                   smalt_ms / ffmpeg_ms if ffmpeg_ms > 0 else float('nan'), time.time() - started))
            with open(os.path.join(out, 'rounds.json'), 'w', encoding='utf-8') as handle:
                json.dump({'environment': environment, 'records': records, 'failures': failures}, handle, indent=1)

    figures = desktop_figures()
    results = summarize(rows, counts, records)
    write_tsv(os.path.join(out, 'stillimage.tsv'), results, all_threads, figures)
    text = markdown(environment, results, all_threads, figures, args, failures)
    with open(os.path.join(out, 'stillimage.md'), 'w', encoding='utf-8', newline='\n') as handle:
        handle.write(text)
    if args.summary:
        with open(args.summary, 'a', encoding='utf-8') as handle:
            handle.write(text)
    print(text)
    return 1 if failures else 0


if __name__ == '__main__':
    sys.exit(main())

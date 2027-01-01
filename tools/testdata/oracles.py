"""Installs and checks the black-box oracle tools of Smalt's tests, as tools/testdata/oracles.tsv pins them.

Usage:
  python tools/testdata/oracles.py install [--github]   install the tools of this platform
  python tools/testdata/oracles.py versions [--out F]   print (and write) the version of every installed tool
  python tools/testdata/oracles.py required             print the executables this platform provisions

The platform is linux-x64, linux-arm64, windows-x64 or macos-arm64. Downloads are verified against their SHA-256
and kept in <root>/downloads, extracted and built tools in <root>/<platform> (root: ~/.smalt/oracles, or
SMALT_ORACLES), so a CI cache of the root skips everything but the package managers. Package-manager tools
(apt, Homebrew, MSYS2) are installed on every run and their versions recorded by "versions".

With --github, install appends the tool directories to GITHUB_PATH (in increasing precedence, so the pinned
directories come first), and sets in GITHUB_ENV SMALT_TEST_REQUIRE_ORACLES to the provisioned executables, which
makes the test kit fail instead of skipping when one of them is missing. install fails when any tool of the
platform cannot be installed; versions fails when a provisioned executable is not on PATH or resolves outside
the directory that provides it, or when ffmpeg lacks, or cannot run, a component of
tools/testdata/ffmpeg-oracle/features.tsv (the checks of tools/testdata/ffmpeg-oracle/check.py).
"""
import argparse
import hashlib
import os
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
MANIFEST = os.path.join(HERE, 'oracles.tsv')
# The library sources of libpng 1.6, and the macros that turn off its SIMD filters.
# The encoder half of giflib 5.2.2 (MIT), which smalt-gifenc drives.
GIFLIB_SOURCES = ['egif_lib.c', 'gif_err.c', 'gif_hash.c', 'gifalloc.c', 'openbsd-reallocarray.c']
# The encoder of Apple's ALAC library (codec/, Apache-2.0), which smalt-alacenc drives; ag_dec.c holds the
# parameter setup the encoder calls.
ALAC_SOURCES = ['ALACEncoder.cpp', 'ag_enc.c', 'ag_dec.c', 'dp_enc.c', 'matrix_enc.c', 'ALACBitUtilities.c',
                'EndianPortable.c']
LIBPNG_SOURCES = ['png.c', 'pngerror.c', 'pngget.c', 'pngmem.c', 'pngpread.c', 'pngread.c', 'pngrio.c',
                  'pngrtran.c', 'pngrutil.c', 'pngset.c', 'pngtrans.c', 'pngwio.c', 'pngwrite.c', 'pngwtran.c',
                  'pngwutil.c']
LIBPNG_SIMD = ['PNG_ARM_NEON_OPT', 'PNG_INTEL_SSE_OPT', 'PNG_MIPS_MSA_OPT', 'PNG_MIPS_MMI_OPT',
               'PNG_POWERPC_VSX_OPT', 'PNG_LOONGARCH_LSX_OPT', 'PNG_RISCV_RVV_OPT']
COLUMNS = ['platform', 'package', 'version', 'method', 'source', 'sha256', 'path', 'provides']
WINDOWS = os.name == 'nt'
MSYS2 = os.environ.get('SMALT_MSYS2', 'C:/msys64')
EXE = '.exe' if WINDOWS else ''
# The least release of a tool that not every platform pins. GPAC 2.2.1 gives up every MP4 whose channel layout lists its speakers.
LEAST = {'MP4Box': (26, 7)}
PACKAGE_MANAGERS = ('apt', 'brew', 'msys2')
SYSTEM_DIRECTORIES = ('/bin', '/usr/bin', '/usr/local/bin')
# The libargparse revision of libavif 1.3.0 (cmake/Modules/LocalLibargparse.cmake), MIT, with its SHA-256.
LIBARGPARSE = ('https://codeload.github.com/kmurray/libargparse/tar.gz/ee74d1b53bd680748af14e737378de57e2a0a954',
               '7727b0498851e5b6a6fcd734eb667a8a231897e2c86a357aec51cc0664813060')

# The version option of each executable; the first non-empty output line is recorded.
VERSION_ARGS = {
    'ffmpeg': ['-version'], 'ffprobe': ['-version'], 'cwebp': ['-version'], 'dwebp': ['-version'],
    'webpmux': ['-version'], 'img2webp': ['-version'], 'gif2webp': ['-version'], 'webpinfo': ['-version'],
    'cjxl': ['--version'], 'djxl': ['--version'],
    'cjpeg': ['-version'], 'djpeg': ['-version'], 'jpegtran': ['-version'], 'exiftool': ['-ver'],
    'flac': ['--version'], 'metaflac': ['--version'], 'mkvextract': ['--version'], 'opusenc': ['--version'], 'opusdec': ['--version'], 'opus_compare': [],
    'tiffcp': [], 'tiffinfo': ['-v'], 'tiffdump': [], 'tiff2rgba': [], 'MP4Box': ['-version'], 'gpac': ['-version'],
    'mkvmerge': ['--version'], 'mkvinfo': ['--version'], 'mkvalidator': ['--version'], 'tsp': ['--version'],
    'sox': ['--version'], 'smalt-pngdump': [], 'smalt-lcmsdump': [], 'smalt-gifenc': [], 'smalt-alacenc': [],
    'ultrahdr_app': [], 'avifgainmaputil': ['--version'], 'avifdec': ['--version'], 'x265': ['--version'],
}
VERSION_MARKERS = ('version', 'libtiff', 'usage', 'exiftool', ' v', 'copyright')


def current_platform():
    machine = platform.machine().lower()
    arch = 'arm64' if machine in ('arm64', 'aarch64') else 'x64'
    if WINDOWS:
        return 'windows-' + arch
    if sys.platform == 'darwin':
        return 'macos-' + arch
    return 'linux-' + arch


def root():
    return os.environ.get('SMALT_ORACLES') or os.path.join(os.path.expanduser('~'), '.smalt', 'oracles')


def rows(target):
    found = []
    with open(MANIFEST, encoding='utf-8') as file:
        for line in file:
            line = line.rstrip('\r\n')
            if not line or line.startswith('#'):
                continue
            values = line.split('\t')
            if len(values) != len(COLUMNS):
                raise SystemExit('oracles.tsv: %d columns instead of %d: %s' % (len(values), len(COLUMNS), line))
            row = dict(zip(COLUMNS, values))
            if row['platform'] == target:
                found.append(row)
    if not found:
        raise SystemExit('oracles.tsv has no row for platform ' + target)
    return found


def provided(row):
    """Returns (name, file) pairs of the executables a row provides."""
    pairs = []
    for entry in row['provides'].split(','):
        name, _, file = entry.partition('=')
        pairs.append((name, file or name))
    return pairs


def run(command, cwd=None, env=None, shell=False):
    print('+ ' + (command if isinstance(command, str) else ' '.join(command)), flush=True)
    subprocess.run(command, cwd=cwd, env=env, shell=shell, check=True)


def run_retrying(command, cwd=None, env=None, attempts=4):
    """Runs a package manager command, retrying with a growing pause when it fails: the package mirrors answer the
    many runners of a workflow that install at once with HTTP 429."""
    for attempt in range(1, attempts + 1):
        try:
            run(command, cwd=cwd, env=env)
            return
        except subprocess.CalledProcessError:
            if attempt == attempts:
                raise
            pause = 60 * attempt
            print(f'  attempt {attempt} failed; retrying in {pause} s', flush=True)
            time.sleep(pause)


def sudo():
    return [] if WINDOWS or os.geteuid() == 0 else ['sudo']


def download(url, sha256):
    target_dir = os.path.join(root(), 'downloads', sha256)
    name = os.path.basename(url.rstrip('/'))
    if name == 'download':
        name = os.path.basename(url.rstrip('/')[:-len('/download')])
    target = os.path.join(target_dir, name)
    if os.path.isfile(target) and digest(target) == sha256:
        return target
    os.makedirs(target_dir, exist_ok=True)
    last = None
    for attempt in range(5):
        partial = target + '.part'
        try:
            request = urllib.request.Request(url, headers={'User-Agent': 'smalt-oracles'})
            with urllib.request.urlopen(request, timeout=120) as response, open(partial, 'wb') as out:
                shutil.copyfileobj(response, out, 1 << 20)
            actual = digest(partial)
            if actual != sha256:
                raise SystemExit('%s has SHA-256 %s, expected %s' % (url, actual, sha256))
            os.replace(partial, target)
            return target
        except (OSError, urllib.error.URLError) as error:
            last = error
            print('download of %s failed (%s), retrying' % (url, error), flush=True)
            import time
            time.sleep(10 * (attempt + 1))
    raise SystemExit('cannot download %s: %s' % (url, last))


def digest(path):
    sha = hashlib.sha256()
    with open(path, 'rb') as file:
        for block in iter(lambda: file.read(1 << 20), b''):
            sha.update(block)
    return sha.hexdigest()


def extract(archive, directory):
    """Extracts a zip or tar archive, keeping the executable bits of tar members, or with 7-Zip a Windows installer, which
    is not run."""
    os.makedirs(directory, exist_ok=True)
    if archive.endswith('.exe') and not zipfile.is_zipfile(archive):
        program = shutil.which('7z') or os.path.join(os.environ.get('ProgramFiles', ''), '7-Zip', '7z.exe')
        if not os.path.isfile(program):
            raise SystemExit('%s needs 7-Zip' % archive)
        run([program, 'x', '-y', '-bso0', '-bsp0', '-o' + directory, archive])
        return
    if archive.endswith('.zip') or zipfile.is_zipfile(archive):
        with zipfile.ZipFile(archive) as zipped:
            for member in zipped.infolist():
                name = member.filename.replace('\\', '/')
                if name.startswith('/') or '..' in name.split('/'):
                    raise SystemExit('unsafe path in %s: %s' % (archive, name))
                path = os.path.join(directory, *name.split('/'))
                if name.endswith('/'):
                    os.makedirs(path, exist_ok=True)
                    continue
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with zipped.open(member) as source, open(path, 'wb') as out:
                    shutil.copyfileobj(source, out)
                mode = (member.external_attr >> 16) & 0o777
                if mode and not WINDOWS:
                    os.chmod(path, mode)
        return
    with tarfile.open(archive) as tarred:
        tarred.extractall(directory, filter='tar')


def home(row):
    return os.path.join(root(), row['platform'], '%s-%s' % (row['package'], row['version']))


def bin_dir(target):
    return os.path.join(root(), target, 'bin')


def install_archive(row):
    directory = home(row)
    marker = os.path.join(directory, '.installed')
    path = row['path']
    if not os.path.isfile(marker) or open(marker).read() != row['sha256']:
        shutil.rmtree(directory, ignore_errors=True)
        extract(download(row['source'], row['sha256']), directory)
        inner, bang, rest = path.partition('!')
        if bang:
            extract(os.path.join(directory, inner), directory)
            path = rest
        with open(marker, 'w') as file:
            file.write(row['sha256'])
    else:
        path = path.partition('!')[2] or path
    tools = os.path.join(directory, *path.split('/'))
    for name, file in provided(row):
        source = os.path.join(tools, file + EXE)
        if not os.path.isfile(source) and not WINDOWS:
            source = os.path.join(tools, file)
        target = os.path.join(tools, name + EXE)
        if name != file and not os.path.isfile(target):
            shutil.copy2(source, target)
        if not WINDOWS and os.path.isfile(target):
            os.chmod(target, os.stat(target).st_mode | 0o755)
    return tools


def script_home(row):
    """Returns the prefix of a script row, next to the root so that its CI cache can be kept apart."""
    return os.path.join(os.path.dirname(root()), '%s-%s' % (row['package'], row['version']))


def install_script(row):
    """Runs the build script of a row (a path from the repository root) with the row's prefix; on Windows with
    MSYS2's own Python in a UCRT64 login shell, so that the script can run configure scripts."""
    script = os.path.join(os.path.dirname(os.path.dirname(HERE)), *row['source'].split('/'))
    home = script_home(row)
    if WINDOWS:
        bash = os.path.join(MSYS2, 'usr', 'bin', 'bash.exe')
        env = dict(os.environ, MSYSTEM='UCRT64', CHERE_INVOKING='1')
        run([bash, '-lc', 'pacman -S --noconfirm --needed python'], env=env)
        # /usr/bin/python3, the msys Python just installed: a UCRT64 shell puts a MinGW Python first on PATH where
        # one is installed, and the script needs MSYS2's own to run the configure scripts
        run([bash, '-lc', '/usr/bin/python3 "$(cygpath -u "$0")" --prefix "$(cygpath -u "$1")"', script, home],
            env=env)
    else:
        run([sys.executable, script, '--prefix', home])
    return os.path.join(home, 'bin')


def install_deb(row):
    package = download(row['source'], row['sha256'])
    run(sudo() + ['apt-get', 'install', '-y', '--no-install-recommends', '--allow-downgrades', package])
    return row['path']


def install_macpkg(row):
    image = download(row['source'], row['sha256'])
    if row['source'].endswith('.pkg'):
        # A release published as a bare installer package rather than a disk image (KTX-Software's).
        run(sudo() + ['installer', '-pkg', image, '-target', '/'])
        return row['path']
    mount = tempfile.mkdtemp(prefix='smalt-oracle-')
    run(['hdiutil', 'attach', '-nobrowse', '-readonly', '-mountpoint', mount, image])
    try:
        packages = [name for name in os.listdir(mount) if name.endswith('.pkg')]
        if not packages:
            raise SystemExit('no package in ' + image)
        run(sudo() + ['installer', '-pkg', os.path.join(mount, packages[0]), '-target', '/'])
    finally:
        run(['hdiutil', 'detach', mount])
    return row['path']


def install_apt(row):
    run(sudo() + ['apt-get', 'update', '-q'])
    run(sudo() + ['apt-get', 'install', '-y', '-q', '--no-install-recommends'] + row['source'].split())
    return None if row['path'] == '-' else row['path']


def brew_env():
    env = dict(os.environ)
    env.update(HOMEBREW_NO_AUTO_UPDATE='1', HOMEBREW_NO_INSTALL_CLEANUP='1',
               HOMEBREW_NO_INSTALLED_DEPENDENTS_CHECK='1', HOMEBREW_NO_ENV_HINTS='1')
    return env


def install_brew(row):
    run(['brew', 'install', '--quiet'] + row['source'].split(), env=brew_env())
    if row['path'] == '-':
        return None
    if row['path'].startswith('brew:'):
        formula, _, rest = row['path'][len('brew:'):].partition('/')
        prefix = subprocess.run(['brew', '--prefix', formula], check=True, capture_output=True, text=True,
                                env=brew_env()).stdout.strip()
        return os.path.join(prefix, rest)
    return row['path']


def install_msys2(row):
    # The package database of the runner image is used as it is: refreshing it would make these packages newer than
    # the toolchain the ffmpeg build installed from the same database, which pacman refuses as a partial upgrade.
    pacman = os.path.join(MSYS2, 'usr', 'bin', 'pacman.exe')
    run_retrying([pacman, '-S', '--noconfirm', '--needed'] + row['source'].split())
    return row['path']


def toolchain_env(target):
    env = dict(os.environ)
    if target.startswith('windows'):
        env['PATH'] = os.path.join(MSYS2, 'ucrt64', 'bin') + os.pathsep + os.path.join(MSYS2, 'usr', 'bin') \
            + os.pathsep + env.get('PATH', '')
        env['MSYSTEM'] = 'UCRT64'
    return env


def compiler(target):
    if target.startswith('windows'):
        return [os.path.join(MSYS2, 'ucrt64', 'bin', 'gcc.exe'), '-static']
    return ['cc']


def cxx_compiler(target):
    """Returns the C++ compiler of the reference decoders: g++ everywhere, Homebrew's on macOS (the newest one
    installed), whose system compiler, clang, rejects the pre-standard C++ they are written in."""
    if target.startswith('windows'):
        return os.path.join(MSYS2, 'ucrt64', 'bin', 'g++.exe')
    if target.startswith('macos'):
        for version in range(16, 11, -1):
            found = shutil.which('g++-%d' % version)
            if found:
                return found
        raise SystemExit('no Homebrew g++ (brew install gcc)')
    return 'g++'


def source_tree(row, work):
    archive = download(row['source'], row['sha256'])
    extract(archive, work)
    entries = [entry for entry in os.listdir(work) if os.path.isdir(os.path.join(work, entry))]
    return os.path.join(work, entries[0]) if len(entries) == 1 else work


def cmake(target):
    """Returns the CMake executable: MSYS2's on Windows, so that the MinGW builds find its toolchain."""
    return os.path.join(MSYS2, 'ucrt64', 'bin', 'cmake.exe') if target.startswith('windows') else 'cmake'


def configure(tree, build_dir, target=None):
    """Returns the CMake configure command of a Release build; old minimum versions are accepted by CMake 4.

    With a Windows target the build uses MSYS2's MinGW toolchain with Ninja and links the executables statically."""
    command = [cmake(target or ''), '-S', tree, '-B', build_dir, '-DCMAKE_BUILD_TYPE=Release',
               '-DCMAKE_POLICY_VERSION_MINIMUM=3.5']
    if target and target.startswith('windows'):
        ucrt = os.path.join(MSYS2, 'ucrt64', 'bin')
        command += ['-G', 'Ninja', '-DCMAKE_MAKE_PROGRAM=' + os.path.join(ucrt, 'ninja.exe'),
                    '-DCMAKE_C_COMPILER=' + os.path.join(ucrt, 'gcc.exe'),
                    '-DCMAKE_CXX_COMPILER=' + os.path.join(ucrt, 'g++.exe'),
                    '-DCMAKE_ASM_NASM_COMPILER=' + os.path.join(ucrt, 'nasm.exe'),
                    '-DCMAKE_EXE_LINKER_FLAGS=-static']
    return command


def build_all(build_dir, target, env, *targets):
    """Builds a configured CMake tree, the given targets or all of them."""
    command = [cmake(target), '--build', build_dir, '--config', 'Release', '--parallel']
    if targets:
        command += ['--target'] + list(targets)
    run(command, env=env)


def find_file(directory, name):
    """Returns the first file of a name under a directory, failing when there is none."""
    for parent, _, files in os.walk(directory):
        if name in files:
            return os.path.join(parent, name)
    raise SystemExit('the build produced no ' + name)


def build(row, target):
    out = bin_dir(target)
    os.makedirs(out, exist_ok=True)
    name = row['package']
    executable = os.path.join(out, name + EXE)
    stamp = os.path.join(out, '.' + name)
    key = '%s %s %s' % (row['version'], row['sha256'], digest(__file__))
    if name == 'smalt-gifenc':
        key += ' ' + digest(os.path.join(HERE, 'gif-oracle', 'smalt-gifenc.c'))
    if name == 'smalt-alacenc':
        key += ' ' + digest(os.path.join(HERE, 'alac-oracle', 'smalt-alacenc.cpp'))
    if name == 'exiftool':
        key += ' ' + digest(os.path.join(HERE, 'exiftool-oracle', 'exiftool-launcher.c'))
    outputs = [os.path.join(out, tool + EXE) for tool, _ in provided(row)]
    if all(os.path.isfile(path) for path in outputs) and os.path.isfile(stamp) and open(stamp).read() == key:
        return out
    env = toolchain_env(target)
    with tempfile.TemporaryDirectory(prefix='smalt-oracle-') as work:
        if name == 'opus_compare':
            tree = source_tree(row, work)
            run(compiler(target) + ['-O2', '-o', executable, os.path.join(tree, 'src', 'opus_compare.c'), '-lm'],
                env=env)
        elif name == 'smalt-lcmsdump':
            tree = source_tree(row, work)
            sources = sorted(os.path.join(tree, 'src', file) for file in os.listdir(os.path.join(tree, 'src'))
                             if file.endswith('.c'))
            run(compiler(target) + ['-O2', '-I' + os.path.join(tree, 'include'), '-o', executable,
                                    os.path.join(HERE, 'icc-hdr', 'smalt-lcmsdump.c')] + sources + ['-lm'], env=env)
        elif name == 'smalt-pngdump':
            # libpng is compiled into the program with its prebuilt configuration and without the SIMD filters,
            # so that every platform runs the same library code; zlib is the system's.
            program = os.path.join(HERE, 'png-oracle', 'smalt-pngdump.c')
            tree = source_tree(row, work)
            shutil.copy2(os.path.join(tree, 'scripts', 'pnglibconf.h.prebuilt'), os.path.join(tree, 'pnglibconf.h'))
            sources = [os.path.join(tree, file) for file in LIBPNG_SOURCES]
            run(compiler(target) + ['-O2', '-Wall', '-I' + tree] + ['-D%s=0' % flag for flag in LIBPNG_SIMD]
                + ['-o', executable, program] + sources + ['-lz', '-lm'], env=env)
        elif name == 'libjxl':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            run(configure(tree, build_dir) + [
                '-DBUILD_SHARED_LIBS=OFF', '-DBUILD_TESTING=OFF', '-DJPEGXL_ENABLE_TOOLS=ON',
                '-DJPEGXL_FORCE_SYSTEM_BROTLI=ON', '-DJPEGXL_FORCE_SYSTEM_HWY=ON', '-DJPEGXL_FORCE_SYSTEM_LCMS=ON',
                '-DJPEGXL_ENABLE_SKCMS=OFF', '-DJPEGXL_ENABLE_SJPEG=OFF', '-DJPEGXL_ENABLE_OPENEXR=OFF',
                '-DJPEGXL_ENABLE_BENCHMARK=OFF', '-DJPEGXL_ENABLE_EXAMPLES=OFF', '-DJPEGXL_ENABLE_MANPAGES=OFF',
                '-DJPEGXL_ENABLE_JNI=OFF', '-DJPEGXL_ENABLE_DOXYGEN=OFF', '-DJPEGXL_ENABLE_JPEGLI=OFF',
                '-DJPEGXL_ENABLE_PLUGINS=OFF', '-DJPEGXL_ENABLE_VIEWERS=OFF', '-DJPEGXL_ENABLE_DEVTOOLS=OFF',
                '-DJPEGXL_ENABLE_FUZZERS=OFF'], env=env)
            run(['cmake', '--build', build_dir, '--parallel', '--target', 'cjxl', 'djxl'], env=env)
            for tool in ('cjxl', 'djxl'):
                shutil.copy2(find_file(build_dir, tool + EXE), os.path.join(out, tool + EXE))
        elif name == 'exiftool':
            # Windows only: the Perl distribution of the pinned tag next to a launcher, exiftool.exe, that runs it
            # with the perl on PATH (the runners' Strawberry Perl); the Windows executable is published only for the
            # latest releases.
            tree = source_tree(row, work)
            distribution = os.path.join(out, 'exiftool-perl')
            shutil.rmtree(distribution, ignore_errors=True)
            shutil.copytree(tree, distribution)
            run(compiler(target) + ['-municode', '-O2', '-o', executable,
                                    os.path.join(HERE, 'exiftool-oracle', 'exiftool-launcher.c')], env=env)
        elif name == 'libheif':
            # heif-dec and heif-info with the HEVC (libde265) and AV1 (dav1d) decoders built in, for Linux, whose
            # package (libheif 1.17) has no heif-dec and no AV1 decoder; the other runners take the package
            # managers' libheif.
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            codecs = ['LIBDE265', 'DAV1D']
            others = ['X265', 'AOM_DECODER', 'AOM_ENCODER', 'SvtEnc', 'OpenH264', 'X264', 'FFMPEG_DECODER',
                      'JPEG_DECODER', 'JPEG_ENCODER', 'KVAZAAR', 'OpenJPEG_DECODER', 'OpenJPEG_ENCODER',
                      'OPENJPH_ENCODER', 'VVDEC', 'VVENC', 'UVG266', 'WEBCODECS', 'RAV1E']
            run(configure(tree, build_dir, target) + [
                '-DBUILD_SHARED_LIBS=OFF', '-DBUILD_TESTING=OFF', '-DWITH_EXAMPLES=ON', '-DWITH_GDK_PIXBUF=OFF',
                '-DENABLE_PLUGIN_LOADING=OFF']
                + ['-DWITH_%s=ON' % codec for codec in codecs] + ['-DWITH_%s_PLUGIN=OFF' % codec for codec in codecs]
                + ['-DWITH_%s=OFF' % codec for codec in others], env=env)
            build_all(build_dir, target, env, 'heif-dec', 'heif-info')
            for tool in ('heif-dec', 'heif-info'):
                shutil.copy2(find_file(build_dir, tool + EXE), os.path.join(out, tool + EXE))
        elif name == 'dwebp':
            # libwebp's dwebp without SIMD, for the arm64 runners: the NEON rescaler multiplies by half its scale
            # (vqrdmulh), which rounds some scaled samples otherwise than the C reference and the x86 builds do.
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            run(configure(tree, build_dir, target) + [
                '-DBUILD_SHARED_LIBS=OFF', '-DWEBP_ENABLE_SIMD=OFF', '-DWEBP_BUILD_DWEBP=ON',
                '-DWEBP_BUILD_CWEBP=OFF', '-DWEBP_BUILD_GIF2WEBP=OFF', '-DWEBP_BUILD_IMG2WEBP=OFF',
                '-DWEBP_BUILD_VWEBP=OFF', '-DWEBP_BUILD_WEBPINFO=OFF', '-DWEBP_BUILD_WEBPMUX=OFF',
                '-DWEBP_BUILD_ANIM_UTILS=OFF', '-DWEBP_BUILD_EXTRAS=OFF'], env=env)
            build_all(build_dir, target, env, 'dwebp')
            shutil.copy2(find_file(build_dir, 'dwebp' + EXE), executable)
        elif name == 'libtiff':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            # The codecs are those every platform's package manager provides (oracles.tsv): zlib, libjpeg, LZMA,
            # Zstandard, WebP and libdeflate; JBIG and LERC are left out everywhere. On Linux libjpeg is the pinned
            # libjpeg-turbo 3.1.3 of its official package (installed by an earlier row) instead: Ubuntu's 2.1 has no
            # 12-bit API, so a libtiff built on it fails every 12-bit JPEG strip.
            codecs = []
            turbo = '/opt/libjpeg-turbo'
            if (target or '').startswith('linux'):
                library = next((path for path in (os.path.join(turbo, directory, 'libjpeg.a')
                                                  for directory in ('lib64', 'lib')) if os.path.isfile(path)), None)
                if library is None or not os.path.isfile(os.path.join(turbo, 'include', 'jpeglib.h')):
                    raise SystemExit('libtiff needs the libjpeg-turbo package of oracles.tsv in ' + turbo)
                codecs = ['-DJPEG_INCLUDE_DIR=' + os.path.join(turbo, 'include'), '-DJPEG_LIBRARY=' + library,
                          '-DJPEG_LIBRARY_RELEASE=' + library]
            run(configure(tree, build_dir, target) + ['-DBUILD_SHARED_LIBS=OFF', '-Dtiff-docs=OFF',
                                                      '-Dtiff-tests=OFF', '-Dtiff-contrib=OFF', '-Djbig=OFF',
                                                      '-Dlerc=OFF', '-Dzlib=ON', '-Djpeg=ON', '-Dlzma=ON',
                                                      '-Dzstd=ON', '-Dwebp=ON', '-Dlibdeflate=ON'] + codecs, env=env)
            build_all(build_dir, target, env)
            for tool in ('tiffcp', 'tiffinfo', 'tiffdump', 'tiff2rgba'):
                shutil.copy2(find_file(build_dir, tool + EXE), os.path.join(out, tool + EXE))
        elif name == 'flac':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            run(configure(tree, build_dir, target) + ['-DBUILD_SHARED_LIBS=OFF', '-DBUILD_DOCS=OFF',
                                                      '-DBUILD_EXAMPLES=OFF', '-DBUILD_TESTING=OFF',
                                                      '-DBUILD_CXXLIBS=OFF', '-DINSTALL_MANPAGES=OFF',
                                                      '-DWITH_OGG=OFF'], env=env)
            build_all(build_dir, target, env)
            shutil.copy2(find_file(build_dir, 'flac' + EXE), executable)
            shutil.copy2(find_file(build_dir, 'metaflac' + EXE), os.path.join(os.path.dirname(executable),
                                                                            'metaflac' + EXE))
        elif name == 'libjpeg-turbo':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            run(configure(tree, build_dir, target) + ['-DENABLE_SHARED=OFF', '-DENABLE_STATIC=ON',
                                                      '-DWITH_TURBOJPEG=OFF'], env=env)
            build_all(build_dir, target, env)
            # A static-only build names the programs <tool>-static.
            for tool in ('cjpeg', 'djpeg', 'jpegtran'):
                shutil.copy2(find_file(build_dir, tool + '-static' + EXE), os.path.join(out, tool + EXE))
        elif name == 'smalt-gifenc':
            # giflib's encoder compiled into the program, so that every platform runs the same library code.
            tree = source_tree(row, work)
            sources = [os.path.join(tree, file) for file in GIFLIB_SOURCES]
            run(compiler(target) + ['-O2', '-I' + tree, '-o', executable,
                                    os.path.join(HERE, 'gif-oracle', 'smalt-gifenc.c')] + sources, env=env)
        elif name == 'smalt-alacenc':
            # The library's encoder compiled into the program with g++, as its own makefile builds every file. Its
            # byte-order helpers recognize only x86 as little-endian, so the macro is given for every runner, all
            # of which are little-endian.
            tree = source_tree(row, work)
            codec = os.path.join(tree, 'codec')
            sources = [os.path.join(codec, file) for file in ALAC_SOURCES]
            command = [cxx_compiler(target), '-O2', '-w', '-DTARGET_RT_LITTLE_ENDIAN=1', '-I' + codec, '-o',
                       executable, os.path.join(HERE, 'alac-oracle', 'smalt-alacenc.cpp')] + sources
            run(command + (['-static'] if target.startswith('windows') else []), env=env)
        elif name == 'libultrahdr':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            # The lookup tables of the transfer functions and gains (USE_*_LUT in gainmapmath.h) are turned off, so
            # that the oracle computes them exactly: its 65536-entry PQ table, indexed by linear light, is off by
            # tens of 10-bit code values in the darks.
            header = os.path.join(tree, 'lib', 'include', 'ultrahdr', 'gainmapmath.h')
            with open(header, encoding='utf-8') as file:
                text = file.read()
            for lut in ('SRGB_INVOETF', 'HLG_OETF', 'PQ_OETF', 'HLG_INVOETF', 'PQ_INVOETF', 'APPLY_GAIN'):
                old = '#define USE_%s_LUT 1' % lut
                if old not in text:
                    raise SystemExit('gainmapmath.h has no ' + old)
                text = text.replace(old, '#define USE_%s_LUT 0' % lut)
            with open(header, 'w', encoding='utf-8') as file:
                file.write(text)
            # ultrahdrcommon.h uses uint8_t without including <cstdint>, which GCC 15's headers no longer pull in.
            common = os.path.join(tree, 'lib', 'include', 'ultrahdr', 'ultrahdrcommon.h')
            with open(common, encoding='utf-8') as file:
                text = file.read()
            with open(common, 'w', encoding='utf-8') as file:
                file.write('#include <cstdint>\n' + text)
            # The scalar kernels give every platform the same arithmetic; libjpeg is the package manager's
            # libjpeg-turbo, and the gain map metadata is written in its ISO 21496-1 form only, the default.
            run(configure(tree, build_dir, target) + ['-DUHDR_BUILD_EXAMPLES=ON', '-DUHDR_BUILD_TESTS=OFF',
                                                      '-DUHDR_BUILD_DEPS=OFF', '-DUHDR_ENABLE_INSTALL=OFF',
                                                      '-DUHDR_ENABLE_INTRINSICS=OFF', '-DUHDR_BUILD_JAVA=OFF',
                                                      '-DBUILD_SHARED_LIBS=OFF'], env=env)
            build_all(build_dir, target, env, 'ultrahdr_app')
            shutil.copy2(find_file(build_dir, 'ultrahdr_app' + EXE), os.path.join(out, 'ultrahdr_app' + EXE))
        elif name == 'libavif':
            tree = source_tree(row, work)
            # avifgainmaputil parses its arguments with libargparse, which libavif fetches with git unless it is in
            # ext/; the pinned revision of LocalLibargparse.cmake is unpacked there instead.
            argparse_work = os.path.join(work, 'argparse')
            os.makedirs(argparse_work)
            extract(download(LIBARGPARSE[0], LIBARGPARSE[1]), argparse_work)
            argparse_tree = os.path.join(argparse_work, os.listdir(argparse_work)[0])
            shutil.move(argparse_tree, os.path.join(tree, 'ext', 'libargparse'))
            build_dir = os.path.join(work, 'build')
            # Decoding only, through the package manager's dav1d; libxml2 reads the XMP of JPEG gain maps where
            # it links statically without extra work, that is everywhere but Windows.
            run(configure(tree, build_dir, target) + [
                '-DBUILD_SHARED_LIBS=OFF', '-DAVIF_BUILD_APPS=ON', '-DAVIF_CODEC_DAV1D=SYSTEM',
                '-DAVIF_CODEC_AOM=OFF', '-DAVIF_JPEG=SYSTEM', '-DAVIF_ZLIBPNG=SYSTEM', '-DAVIF_LIBYUV=OFF',
                '-DAVIF_LIBSHARPYUV=OFF', '-DAVIF_BUILD_TESTS=OFF', '-DAVIF_BUILD_MAN_PAGES=OFF',
                '-DAVIF_LIBXML2=' + ('OFF' if target.startswith('windows') else 'SYSTEM')], env=env)
            build_all(build_dir, target, env, 'avifgainmaputil', 'avifdec')
            for tool in ('avifgainmaputil', 'avifdec'):
                shutil.copy2(find_file(build_dir, tool + EXE), os.path.join(out, tool + EXE))
        elif name == 'smalt-hmdec':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            # HM builds with every warning as an error, which newer compilers than its own CI's turn into failures,
            # and with -msse4.1 on every GCC or Clang target, which arm64 compilers reject; neither changes the
            # decoder's arithmetic, which is integer.
            lists = os.path.join(tree, 'CMakeLists.txt')
            with open(lists, encoding='utf-8') as file:
                text = file.read()
            for old, new in ((' warnings-as-errors', ''),
                             ('add_compile_options( "-msse4.1" )',
                              'if( CMAKE_SYSTEM_PROCESSOR MATCHES "x86|AMD64|amd64|i.86" )\n'
                              '    add_compile_options( "-msse4.1" )\n  endif()')):
                if old not in text:
                    raise SystemExit('HM CMakeLists.txt has no ' + old.strip())
                text = text.replace(old, new)
            with open(lists, 'w', encoding='utf-8') as file:
                file.write(text)
            run(configure(tree, build_dir, target), env=env)
            build_all(build_dir, target, env, 'TAppDecoder')
            shutil.copy2(find_file(tree, 'TAppDecoder' + EXE), executable)
        elif name == 'gpac':
            # for Linux, whose package (2.2.1) gives up every MP4 whose channel layout lists its speakers
            tree = source_tree(row, work)
            run(['./configure', '--static-bin'], cwd=tree, env=env)
            run(['make', '-j%d' % (os.cpu_count() or 2)], cwd=tree, env=env)
            for tool in ('MP4Box', 'gpac'):
                shutil.copy2(os.path.join(tree, 'bin', 'gcc', tool), os.path.join(out, tool))
        elif name == 'mkvalidator':
            tree = source_tree(row, work)
            build_dir = os.path.join(work, 'build')
            # Windows builds with the runner's Visual Studio, as the project's own CI does (its entry point
            # does not link with MinGW).
            run(configure(tree, build_dir),
                env=None if target.startswith('windows') else env)
            run(['cmake', '--build', build_dir, '--config', 'Release', '--target', 'mkvalidator', '--parallel'],
                env=None if target.startswith('windows') else env)
            shutil.copy2(find_file(build_dir, 'mkvalidator' + EXE), executable)
        else:
            raise SystemExit('no build recipe for ' + name)
    with open(stamp, 'w') as file:
        file.write(key)
    return out


def command_install(arguments):
    target = current_platform()
    directories = []
    managed = []
    for row in rows(target):
        method = row['method']
        print('== %s %s (%s)' % (row['package'], row['version'], method), flush=True)
        if method == 'archive':
            directory = install_archive(row)
        elif method == 'deb':
            directory = install_deb(row)
        elif method == 'macpkg':
            directory = install_macpkg(row)
        elif method == 'apt':
            directory = install_apt(row)
        elif method == 'brew':
            directory = install_brew(row)
        elif method == 'msys2':
            directory = install_msys2(row)
        elif method == 'build':
            directory = build(row, target)
        elif method == 'script':
            directory = install_script(row)
        else:
            raise SystemExit('unknown method ' + method)
        # A package that installs into a system directory (TSDuck's into /usr/bin) is on PATH already; putting that
        # directory first would shadow the tools the workflow set up, such as its JDK.
        if directory and os.path.normpath(directory) not in SYSTEM_DIRECTORIES:
            (managed if method in PACKAGE_MANAGERS else directories).append(os.path.normpath(directory))
    # The pinned rows take precedence in manifest order, the package managers' directories (which may hold other
    # builds of the same tools as dependencies) come last; GITHUB_PATH gives precedence to later entries.
    ordered = list(dict.fromkeys(directories + managed))
    if arguments.github:
        with open(os.environ['GITHUB_PATH'], 'a', encoding='utf-8') as file:
            for directory in reversed(ordered):
                file.write(directory + '\n')
        with open(os.environ['GITHUB_ENV'], 'a', encoding='utf-8') as file:
            file.write('SMALT_TEST_REQUIRE_ORACLES=%s\n' % ','.join(required(target)))
    print('tool directories, highest precedence first:')
    for directory in ordered:
        print('  ' + directory)
    return 0


def required(target):
    names = []
    for row in rows(target):
        names.extend(name for name, _ in provided(row))
    return list(dict.fromkeys(names))


def owner(target):
    """Maps each executable to the directory it must resolve in, for the rows that put a directory on PATH."""
    owners = {}
    for row in rows(target):
        if row['method'] == 'archive':
            path = row['path']
            path = path.partition('!')[2] or path
            directory = os.path.join(home(row), *path.split('/'))
        elif row['method'] == 'build':
            directory = bin_dir(target)
        elif row['method'] == 'script':
            directory = os.path.join(script_home(row), 'bin')
        elif row['method'] in ('deb', 'macpkg'):
            directory = row['path']
        else:
            continue
        for name, _ in provided(row):
            owners[name] = os.path.normcase(os.path.normpath(directory))
    return owners


def too_old(name, text):
    """Returns why a tool may not judge, from what it says of its version, or None. Homebrew gives macOS the release of the day."""
    if name not in LEAST:
        return None
    found = re.search(r'version (\d+)\.(\d+)', text)
    if found and (int(found[1]), int(found[2])) >= LEAST[name]:
        return None
    return '%s is %s, older than %d.%02d, which reads what an older one refuses' % (
        name, found[0] if found else 'of no version it names', *LEAST[name])


def ffmpeg_check():
    """Loads tools/testdata/ffmpeg-oracle/check.py, the checks of the ffmpeg components."""
    import importlib.util
    spec = importlib.util.spec_from_file_location('ffmpeg_check', os.path.join(HERE, 'ffmpeg-oracle', 'check.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def command_versions(arguments):
    target = current_platform()
    owners = owner(target)
    lines = []
    failures = []
    for name in required(target):
        found = shutil.which(name)
        if found is None:
            failures.append('%s is not on PATH' % name)
            lines.append('%s\t-\tmissing' % name)
            continue
        directory = os.path.normcase(os.path.normpath(os.path.dirname(os.path.realpath(found))))
        expected = owners.get(name)
        if expected and directory != os.path.normcase(os.path.realpath(expected)):
            failures.append('%s resolves to %s, not to %s' % (name, found, expected))
        try:
            result = subprocess.run([found] + VERSION_ARGS.get(name, []), capture_output=True, timeout=60,
                                    stdin=subprocess.DEVNULL)
            output = (result.stdout + result.stderr).decode('utf-8', 'replace')
        except (OSError, subprocess.TimeoutExpired) as error:
            output = 'cannot run: %s' % error
            failures.append('%s cannot run: %s' % (name, error))
        text = [line.strip() for line in output.splitlines() if line.strip()]
        version = next((line for line in text if any(marker in line.lower() for marker in VERSION_MARKERS)),
                       text[0] if text else '?')
        lines.append('%s\t%s\t%s' % (name, found, version[:160]))
        old = too_old(name, output)
        if old:
            failures.append(old)
        if name == 'ffmpeg':
            check = ffmpeg_check()
            missing = check.missing_features(found)
            if not missing:
                missing = check.failing_features(found)
            failures.extend(missing)
            listed = os.path.relpath(check.FFMPEG_FEATURES, os.path.dirname(os.path.dirname(HERE)))
            listed = listed.replace(os.sep, '/')
            summary = '%d missing or failing' % len(missing) if missing else 'all %d present and working' % len(
                check.ffmpeg_features())
            lines.append('ffmpeg features\t%s\t%s' % (listed, summary))
    report = '\n'.join(['# tool\tpath\tversion'] + lines) + '\n'
    print(report)
    if arguments.out:
        with open(arguments.out, 'w', encoding='utf-8') as file:
            file.write('# oracle versions on %s\n' % target)
            file.write(report)
    for failure in failures:
        print('error: ' + failure)
    return 1 if failures else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['install', 'versions', 'required'])
    parser.add_argument('--github', action='store_true')
    parser.add_argument('--out')
    arguments = parser.parse_args()
    if arguments.command == 'install':
        return command_install(arguments)
    if arguments.command == 'versions':
        return command_versions(arguments)
    print(','.join(required(current_platform())))
    return 0


if __name__ == '__main__':
    sys.exit(main())

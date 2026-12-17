#!/usr/bin/env python3
"""Builds libxaac's xaacdec and xaacenc test applications, the black-box USAC decoder and encoder of smalt-mpeg's
tests and fuzz seeds.

libxaac is downloaded at commit 2fbadd57bca46693b7a077bcf1513131106d960c (Apache-2.0, pinned by SHA-256) into
<work directory>/download and its test applications are built with CMake, Ninja and gcc (on Windows from an MSYS2
UCRT64 shell). The script prints the paths of both applications:

    python -I tools/testdata/libxaac.py <work directory>

With --encoder DIR the script copies xaacenc with the impd_drc_config_params.txt it reads from its working directory
into DIR, for the USAC seeds of smalt-mpeg's FuzzSeedWriter (-Dsmalt.fuzz.xaacenc=DIR/xaacenc), and prints the
encoder's path:

    python -I tools/testdata/libxaac.py <work directory> --encoder DIR
"""
import hashlib
import os
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request

COMMIT = '2fbadd57bca46693b7a077bcf1513131106d960c'
URL = 'https://github.com/ittiam-systems/libxaac/archive/' + COMMIT + '.tar.gz'
SHA256 = '9154b93812a11ea9352c609077fc0c276914dd1fbaf0173f0d859529763f8844'

# the MPEG-D DRC configuration the encoder's -drc:1 reads from its working directory; without it the encoder
# silently codes no DRC
DRC_CONFIG = 'impd_drc_config_params.txt'


def fetch(url, target, expected):
    attempt = 0
    while not os.path.exists(target):
        attempt += 1
        try:
            urllib.request.urlretrieve(url, target + '.part')
            os.replace(target + '.part', target)
        except OSError as error:
            if attempt == 4:
                raise SystemExit('cannot download %s: %s' % (url, error))
            print('download of %s failed (%s), retrying in %d s' % (url, error, 20 * attempt), flush=True)
            time.sleep(20 * attempt)
    digest = hashlib.sha256(open(target, 'rb').read()).hexdigest()
    if digest != expected:
        raise SystemExit(target + ' has SHA-256 ' + digest + ', expected ' + expected)


def build(work):
    download = os.path.join(work, 'download')
    os.makedirs(download, exist_ok=True)
    tarball = os.path.join(download, 'libxaac-' + COMMIT + '.tar.gz')
    fetch(URL, tarball, SHA256)
    source = os.path.join(download, 'libxaac-' + COMMIT)
    if not os.path.isdir(source):
        with tarfile.open(tarball) as archive:
            archive.extractall(download, filter='data')
    binary = os.path.join(work, 'build')
    subprocess.check_call(['cmake', '-G', 'Ninja', '-DCMAKE_BUILD_TYPE=Release', '-DBUILD64=ON',
                           '-DCMAKE_C_COMPILER=gcc', '-S', source, '-B', binary])
    subprocess.check_call(['cmake', '--build', binary, '--target', 'xaacdec', 'xaacenc'])
    suffix = '.exe' if os.name == 'nt' else ''
    executables = [os.path.join(binary, name + suffix) for name in ('xaacdec', 'xaacenc')]
    for executable in executables:
        if not os.path.exists(executable):
            raise SystemExit('the build produced no ' + executable)
    return executables


def install_encoder(work, target):
    """Builds xaacenc and copies it with the DRC configuration its USAC mode reads into target."""
    encoder = build(work)[1]
    parameters = os.path.join(work, 'download', 'libxaac-' + COMMIT, 'test', 'encoder', DRC_CONFIG)
    if not os.path.isfile(parameters):
        raise SystemExit('libxaac ' + COMMIT + ' has no ' + parameters)
    os.makedirs(target, exist_ok=True)
    installed = os.path.join(target, os.path.basename(encoder))
    shutil.copy2(encoder, installed)
    shutil.copy2(parameters, os.path.join(target, DRC_CONFIG))
    return installed


def main():
    arguments = sys.argv[1:]
    if not arguments or arguments[0].startswith('-'):
        raise SystemExit(__doc__)
    work = os.path.abspath(arguments[0])
    if '--encoder' in arguments:
        rest = arguments[arguments.index('--encoder') + 1:]
        if not rest or rest[0].startswith('-'):
            raise SystemExit(__doc__)
        print(install_encoder(work, os.path.abspath(rest[0])))
        return
    for executable in build(work):
        print(executable)


if __name__ == '__main__':
    main()

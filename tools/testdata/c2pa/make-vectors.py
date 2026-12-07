"""Writes the C2PA Content Credentials test vectors of smalt-image.

Usage: python -I make-vectors.py <c2patool> <ffmpeg> <cjxl> <heif-enc> <output directory>

<c2patool> is the command line tool of the C2PA reference implementation, c2patool 0.27.23 of c2pa-rs
(https://github.com/contentauth/c2pa-rs, MIT or Apache-2.0), release c2patool-v0.27.23, archive
c2patool-v0.27.23-x86_64-pc-windows-msvc.zip (SHA-256 b3fba7bdfb6f9c0b43d47e50d1db66785404f3e4b687e7127991157852b29cb5),
run as a black box. It signs with the ES256 test certificate and key of its own sample directory
(sample/es256_certs.pem, sample/es256_private.key), which this script takes from beside the executable. The inputs
are synthetic images: ffmpeg's testsrc2 pattern at 64x48 (ffmpeg 8.0.1) written as JPEG, PNG, WebP, GIF and TIFF, the
PNG coded by libjxl's cjxl 0.11 as a JPEG XL container and by libheif's heif-enc as HEIC and AVIF.

The output directory receives, for each extension X of jpg, png, webp, gif, tiff, heic, avif and jxl:

  c2pa-c2patool-input.X        the unsigned input
  c2pa-c2patool-signed.X       c2patool's output: the input with an embedded manifest store of one manifest, titled
                               "Smalt C2PA vector", with a c2pa.actions assertion (c2pa.created, digitalCapture)
  c2pa-c2patool-signed.X.json  c2patool's detailed report of the signed file (-d): the decoded claims and assertions

and, for jpg and png, c2pa-c2patool-signed-large.X with its .json report: a manifest store with an extra 150000-byte
assertion, which JPEG splits over four APP11 segments.

The signatures hold the signing time, so the output differs from run to run; the hosted files are one run's output.
"""
import json
import os
import shutil
import subprocess
import sys

EXTENSIONS = ['jpg', 'png', 'webp', 'gif', 'tiff', 'heic', 'avif', 'jxl']


def manifest(directory, title, large):
    definition = {
        'alg': 'es256',
        'private_key': os.path.join(directory, 'es256_private.key'),
        'sign_cert': os.path.join(directory, 'es256_certs.pem'),
        'claim_generator_info': [{'name': 'smalt-test-vectors', 'version': '1.0'}],
        'title': title,
        'assertions': [
            {'label': 'c2pa.actions', 'data': {'actions': [{
                'action': 'c2pa.created',
                'digitalSourceType': 'http://cv.iptc.org/newscodes/digitalsourcetype/digitalCapture'}]}},
        ],
    }
    if large:
        definition['assertions'].append({'label': 'org.smalt.test.large', 'data': {'filler': 'x' * 150000}})
    path = os.path.join(directory, 'manifest-large.json' if large else 'manifest.json')
    with open(path, 'w', encoding='utf-8') as out:
        json.dump(definition, out)
    return path


def run(arguments, **options):
    subprocess.run(arguments, check=True, **options)


def main():
    if len(sys.argv) != 6:
        sys.exit(__doc__)
    c2patool, ffmpeg, cjxl, heif_enc, out = sys.argv[1:]
    os.makedirs(out, exist_ok=True)
    work = os.path.join(out, 'work')
    os.makedirs(work, exist_ok=True)
    sample = os.path.join(os.path.dirname(os.path.abspath(c2patool)), 'sample')
    for name in ('es256_private.key', 'es256_certs.pem'):
        shutil.copyfile(os.path.join(sample, name), os.path.join(work, name))
    plain = manifest(work, 'Smalt C2PA vector', False)
    large = manifest(work, 'Smalt C2PA large vector', True)
    inputs = {}
    for extension in ('jpg', 'png', 'webp', 'gif', 'tiff'):
        path = os.path.join(out, 'c2pa-c2patool-input.' + extension)
        run([ffmpeg, '-loglevel', 'error', '-y', '-f', 'lavfi', '-i', 'testsrc2=size=64x48', '-frames:v', '1', path])
        inputs[extension] = path
    png = inputs['png']
    inputs['jxl'] = os.path.join(out, 'c2pa-c2patool-input.jxl')
    run([cjxl, png, inputs['jxl'], '--container=1', '-q', '90'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    inputs['heic'] = os.path.join(out, 'c2pa-c2patool-input.heic')
    run([heif_enc, png, '-o', inputs['heic']], stdout=subprocess.DEVNULL)
    inputs['avif'] = os.path.join(out, 'c2pa-c2patool-input.avif')
    run([heif_enc, '-A', png, '-o', inputs['avif']], stdout=subprocess.DEVNULL)
    jobs = [(extension, 'c2pa-c2patool-signed.' + extension, plain) for extension in EXTENSIONS]
    jobs += [(extension, 'c2pa-c2patool-signed-large.' + extension, large) for extension in ('jpg', 'png')]
    for extension, name, definition in jobs:
        signed = os.path.join(out, name)
        run([c2patool, inputs[extension], '-m', definition, '-o', signed, '-f'], stdout=subprocess.DEVNULL)
        with open(signed + '.json', 'wb') as report:
            run([c2patool, signed, '-d'], stdout=report)
    shutil.rmtree(work)


if __name__ == '__main__':
    main()

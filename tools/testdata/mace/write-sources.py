"""Writes the 8-bit sources of the encoded-* fixtures, which QuickTime's own MACE encoder coded, for the tests of
MaceEncoder: MaceEncoderTest codes the same audio and compares its signal-to-noise ratio with QuickTime's.

The sources come from make-fixtures.py's music() with the seeds its main() gives them, so writing them needs no
oracle. The files go to the hosted test data:
testdata.py add containers FILE "generated: tools/testdata/mace/write-sources.py".

    python -I tools/testdata/mace/write-sources.py OUTPUT_DIRECTORY
"""
import importlib.util
import os
import sys

if len(sys.argv) != 2 or sys.argv[1].startswith('-'):
    sys.exit(__doc__)
OUT = sys.argv[1]
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.argv = sys.argv[:1]
spec = importlib.util.spec_from_file_location("make_fixtures", os.path.join(HERE, "make-fixtures.py"))
fixtures = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixtures)
for name, arguments in (("smalt-mace-music-mono.u8", (22050, 1.0, 1, 13)),
                        ("smalt-mace-music-stereo.u8", (22050, 0.5, 2, 14))):
    with open(os.path.join(OUT, name), "wb") as file:
        file.write(fixtures.music(*arguments))

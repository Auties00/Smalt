"""Runs the decoder harness (vecdec.c) on the RFC 8251 vectors and prints the GOLDENS of OpusDecoderGoldenTest.

Usage: python -I tools/testdata/opus-oracle/opus_decoder_goldens.py <vector dir> <oracle dir> <work dir>

Each line: vector, rate, channels, the SHA-256 of the intact int16 decode and of the decode with every seventh
packet from the fourth concealed.
"""
import hashlib
import os
import subprocess
import sys

RATES = [(48000, 2), (16000, 1)]
MORE_RATES = [(24000, 2), (12000, 1), (8000, 2)]


def main():
    vec_dir, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    harness = os.path.join(oracle, "vecdec" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    cases = [(v, r, c) for v in range(1, 13) for r, c in RATES] + [(v, r, c) for v in range(1, 13) for r, c in MORE_RATES]
    for v, rate, channels in cases:
        digests = []
        for lossy in (0, 1):
            out = os.path.join(work, "dec%02d_%d_%d_%d.pcm" % (v, rate, channels, lossy))
            subprocess.check_call([harness, os.path.join(vec_dir, "testvector%02d.bit" % v), str(rate), str(channels),
                                   str(lossy), out])
            digests.append(hashlib.sha256(open(out, "rb").read()).hexdigest())
        print('"%02d %d %d %s %s",' % (v, rate, channels, digests[0], digests[1]))


main()

"""Runs the voice-call harness (call.c) and prints the CsvSource of OpusCallGoldenTest.

Usage: python -I tools/testdata/opus-oracle/call_goldens.py <vector dir> <oracle dir> <work dir>

Each line: input (gen.py), expected loss percentage, the SHA-256 of the bitstream in opus_demo form and of the float
output of the lossy decode.
"""
import hashlib
import os
import subprocess
import sys

CASES = [("speech16k", 10), ("speech16k", 0), ("alt16k", 30), ("gated16k", 10)]


def main():
    vec_dir, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    here = os.path.dirname(os.path.abspath(__file__))
    harness = os.path.join(oracle, "call" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    for name, loss in CASES:
        pcm = os.path.join(work, name + ".pcm")
        if not os.path.exists(pcm):
            subprocess.check_call([sys.executable, "-I", os.path.join(here, "gen.py"), vec_dir, name, pcm])
        bit = os.path.join(work, "call_%s_%d.bit" % (name, loss))
        out = os.path.join(work, "call_%s_%d.f32" % (name, loss))
        subprocess.check_call([harness, pcm, str(loss), bit, out])
        print('"%s, %d, %s, %s",' % (name, loss, hashlib.sha256(open(bit, "rb").read()).hexdigest(),
                                     hashlib.sha256(open(out, "rb").read()).hexdigest()))


main()

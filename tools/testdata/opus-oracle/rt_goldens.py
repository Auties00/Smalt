"""Runs the real-time harness (rtgold.c) and prints the CsvSource of OpusRealtimeGoldenTest.

Usage: python -I tools/testdata/opus-oracle/rt_goldens.py <vector dir> <oracle dir> <work dir>

Each line: input (gen.py), frame duration in ms, schedule, expected loss percentage, encoder reset, decoder reset,
loss mask percentage and seed, then the SHA-256 of the bitstream, of the decoded samples and of the state record.
"""
import hashlib
import os
import subprocess
import sys

CASES = [("speech16k", 60, "true", 10, -1, -1, 10, 1), ("gated16k", 60, "true", 0, 50, 80, 25, 2),
         ("alt16k", 20, "true", 25, 120, -1, 15, 3), ("gated16k", 20, "false", 5, -1, -1, 0, 4),
         ("speech16k", 60, "false", 25, -1, 30, 20, 5)]


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def main():
    vec_dir, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    here = os.path.dirname(os.path.abspath(__file__))
    harness = os.path.join(oracle, "rtgold" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    for case in CASES:
        name = case[0]
        pcm = os.path.join(work, name + ".pcm")
        if not os.path.exists(pcm):
            subprocess.check_call([sys.executable, "-I", os.path.join(here, "gen.py"), vec_dir, name, pcm])
        base = os.path.join(work, "rt_" + "_".join(str(v) for v in case))
        args = [str(v) for v in case[1:]]
        args[1] = "1" if case[2] == "true" else "0"
        subprocess.check_call([harness, pcm] + args + [base + ".bit", base + ".pcm", base + ".state"])
        print('"%s, %s, %s, %s",' % (", ".join(str(v) for v in case), sha(base + ".bit"), sha(base + ".pcm"),
                                     sha(base + ".state")))


main()

"""Runs the CELT harness (celt.c) on the configurations of CeltGoldenTest and prints its CsvSource lines.

Usage: python -I tools/testdata/opus-oracle/celt_goldens.py <vector dir> <oracle dir> <work dir>

<vector dir> is the unpacked RFC 8251 test vectors, <oracle dir> holds the celt harness build.py compiles, <work dir>
receives the streams and decoded outputs. Raw lines: the encoder configuration (the arguments of "celt enc"), then
the SHA-256 of the encoded stream and of its float decode at 48 kHz (every 9th frame concealed) and at 16 kHz; the
decoders must report no final-range mismatch. Rfc8251 lines: vector, rate, channels, loss period and burst, then the
SHA-256 of the float output of "celt bit".
"""
import hashlib
import os
import subprocess
import sys

RAW = [
    "48000 1 960 64000 1 1 10 2 0 24 0 0 0 0 0 1 0",
    "48000 2 960 128000 1 1 10 2 0 24 0 0 0 0 0 2 0",
    "48000 2 960 128000 1 0 10 2 1 24 0 0 0 0 0 2 0",
    "48000 2 960 96000 0 0 10 2 0 24 0 0 0 0 0 2 0",
    "48000 1 480 32000 1 1 5 2 0 16 0 0 0 0 0 1 0",
    "48000 2 240 64000 0 0 8 2 0 24 0 0 0 0 0 2 0",
    "48000 2 120 256000 1 1 10 2 0 24 0 0 0 0 0 2 0",
    "48000 1 120 24000 0 0 3 1 0 24 0 0 0 0 0 1 0",
    "48000 2 960 510000 1 0 10 2 0 24 0 0 0 0 1 2 0",
    "48000 2 960 12000 0 0 0 0 0 24 0 0 0 0 0 2 0",
    "48000 2 960 48000 1 1 7 2 1 24 0 0 0 0 0 1 0",
    "16000 1 320 20000 1 1 10 2 0 24 0 0 0 0 0 1 0",
    "24000 2 480 40000 1 0 9 2 1 24 0 0 0 0 0 2 0",
    "8000 1 160 16000 0 0 4 2 0 16 0 0 0 0 0 1 0",
    "48000 2 960 32000 1 1 10 2 0 24 17 0 0 1 0 2 0",
    "48000 1 480 20000 1 1 10 2 0 24 17 0 0 1 0 1 0",
    "48000 1 960 64000 1 1 10 2 0 24 0 1 0 0 0 1 0",
    "48000 2 960 96000 1 1 10 2 0 24 0 0 1 0 0 2 0",
    "48000 2 960 64000 1 1 10 2 0 24 0 0 0 0 0 2 15",
] + ["48000 2 480 64000 1 1 %d 2 0 24 0 0 0 0 0 2 0" % c for c in range(11)] + [
    "48000 2 960 160000 1 1 8 2 0 24 0 0 0 0 0 2 0",
    "48000 1 960 64000 1 1 10 0 0 24 0 0 0 0 0 1 0",
    "48000 2 960 64000 1 1 10 1 0 24 0 0 0 0 0 2 0",
]
RFC = [(v, rate, ch, loss, burst) for v in ("01", "07", "11") for rate, ch, loss, burst in (
    (48000, 2, 0, 1), (48000, 1, 7, 1), (16000, 2, 7, 1), (8000, 1, 0, 1), (24000, 2, 7, 1), (12000, 1, 0, 1),
    (16000, 1, 0, 1), (8000, 2, 7, 1), (48000, 2, 40, 12), (48000, 1, 40, 12), (16000, 1, 25, 3), (16000, 2, 25, 3))]


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def run(harness, *args):
    mismatches = subprocess.check_output([harness] + [str(a) for a in args], text=True).strip()
    if mismatches and mismatches != "0":
        raise SystemExit("final range mismatches: %s %s" % (mismatches, args))


def main():
    vec_dir, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    harness = os.path.join(oracle, "celt" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    for config in RAW:
        f = config.split()
        name = os.path.join(work, "raw_" + config.replace(" ", "_"))
        subprocess.check_call([harness, "enc", name + ".bit"] + f)
        frame48 = int(f[2]) * (48000 // int(f[0]))
        run(harness, "raw", name + ".bit", name + "_48.f32", 48000, f[1], frame48, f[10], f[15], 9)
        run(harness, "raw", name + ".bit", name + "_16.f32", 16000, f[1], frame48, f[10], f[15], 0)
        print('"%s,%s,%s,%s",' % (config, sha(name + ".bit"), sha(name + "_48.f32"), sha(name + "_16.f32")))
    for v, rate, ch, loss, burst in RFC:
        out = os.path.join(work, "rfc_%s_%d_%d_%d_%d.f32" % (v, rate, ch, loss, burst))
        run(harness, "bit", os.path.join(vec_dir, "testvector%s.bit" % v), out, rate, ch, loss, burst)
        print('"%s,%d,%d,%d,%d,%s",' % (v, rate, ch, loss, burst, sha(out)))


main()

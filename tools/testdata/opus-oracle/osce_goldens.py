"""Runs the neural decoder harness (dnn.c) on the OSCE test bitstreams of OpusDnnGoldenTest and prints
osce-goldens.tsv, or with bwe osce-bwe-goldens.tsv.

Usage: python -I tools/testdata/opus-oracle/osce_goldens.py <archive dir> <oracle dir> <work dir> <tsv> [bwe]

<archive dir> holds osce_testvectors_v0 (the opus-osce-v0-en-subset archive set). The bitstreams and complexities are
the first two columns of the given osce-goldens.tsv; each is decoded with "dnn dec <bitstream> <out> 16000 1
<complexity> 0 0 plc f32", and the line gives the SHA-256 of the output and its number of samples. With bwe each is
decoded at 48 kHz with the OSCE bandwidth extension instead: "dnn dec <bitstream> <out> 48000 1 <complexity> 0 0 plc
f32 bwe".
"""
import hashlib
import os
import subprocess
import sys


def main():
    archive, oracle, work, tsv = sys.argv[1:5]
    bwe = sys.argv[5:] == ["bwe"]
    harness = os.path.join(oracle, "dnn" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    lines = open(tsv, encoding="utf-8").read().splitlines()
    for line in lines:
        if line.startswith("#"):
            print(line)
            continue
        bitstream, complexity = line.split("\t")[:2]
        out = os.path.join(work, "osce_%d.f32" % len(os.listdir(work)))
        subprocess.check_call([harness, "dec", os.path.join(archive, "osce_testvectors_v0", bitstream), out,
                               "48000" if bwe else "16000", "1", complexity, "0", "0", "plc", "f32"]
                              + (["bwe"] if bwe else []), stdout=subprocess.DEVNULL)
        data = open(out, "rb").read()
        print("%s\t%s\t%s\t%d" % (bitstream, complexity, hashlib.sha256(data).hexdigest(), len(data) // 4))


main()

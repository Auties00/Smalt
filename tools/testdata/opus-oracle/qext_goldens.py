"""Runs the quality extension harness (qext.c of the ENABLE_QEXT build) and prints the goldens of OpusQextGoldenTest.

Usage: python -I tools/testdata/opus-oracle/qext_goldens.py <vector dir> <oracle dir> <work dir>

<vector dir> is the unpacked RFC 8251 test vectors, <oracle dir> holds the qext harness build.py compiles, <work dir>
receives the inputs (gen.py) and the bitstreams. The ENCODE lines are: name, input, rate, channels, family ("s" for the
single-stream encoder), application, bitrate, mode, complexity, frame duration in us, OPUS_SET_QEXT, then the SHA-256
of the opus_demo bitstream and of the float decodes of DECODES (little-endian, interleaved; the multistream decodes
use the mapping the encoder printed). The VECTOR lines are: vector, rate, channels, concealment interval, then the
SHA-256 of the float decode of the RFC 8251 vector by the ENABLE_QEXT decoder.
"""
import hashlib
import os
import subprocess
import sys

CONFIGS = [
    "q48_320 hf48000_2_3 48000 2 s audio 320000 vbr 10 20000 1",
    "q48_510cbr hf48000_2_3 48000 2 s audio 510000 cbr 10 20000 1",
    "q48m_256cvbr hf48000_1_3 48000 1 s audio 256000 cvbr 9 10000 1",
    "q48_max5 hf48000_2_3 48000 2 s celt max cbr 10 5000 1",
    "q48_40ms hf48000_2_3 48000 2 s audio 700000 vbr 10 40000 1",
    "q48_low hf48000_2_3 48000 2 s audio 96000 vbr 10 20000 1",
    "q96_512 hf96000_2_3 96000 2 s audio 512000 vbr 10 20000 1",
    "q96_off hf96000_2_3 96000 2 s audio 256000 vbr 10 20000 0",
    "q96m_400 hf96000_1_3 96000 1 s audio 400000 vbr 5 5000 1",
    "q96_celt2_5 hf96000_2_3 96000 2 s celt 640000 cbr 10 2500 1",
    "q96_60ms hf96000_2_3 96000 2 s audio 1000000 vbr 10 60000 1",
    "q96_c0 hf96000_2_3 96000 2 s audio 300000 vbr 0 20000 1",
    "q96_voip24 hfspeech96000_1_3 96000 1 s voip 24000 vbr 10 20000 0",
    "q96_voip48 hfspeech96000_1_3 96000 1 s voip 48000 vbr 10 20000 1",
    "q96_silk hfspeech96000_1_3 96000 1 s silk 32000 vbr 10 20000 1",
    "q96_hybrid hf96000_2_3 96000 2 s voip 64000 vbr 10 20000 1",
    "q96_lowdelay hf96000_2_3 96000 2 s lowdelay 128000 cvbr 8 10000 1",
    "m96_51 hf96000_6_3 96000 6 1 audio 1500000 vbr 10 20000 1",
    "m48_51 hf48000_6_3 48000 6 1 audio 1200000 vbr 10 20000 1",
    "m96_51_off hf96000_6_3 96000 6 1 audio 256000 cbr 10 10000 0",
]

# (rate, loss interval, ignore extensions) of the single-stream decodes; "other" is the other of 48 and 96 kHz
DECODES = [("same", 0, 0), ("same", 7, 0), ("other", 0, 0), ("same", 0, 1), ("24000", 0, 0)]
MS_DECODES = [("same", 0, 0), ("other", 0, 0)]
VECTORS = [(96000, 2, 0), (48000, 2, 0), (96000, 1, 7)]


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def main():
    vec_dir, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    here = os.path.dirname(os.path.abspath(__file__))
    harness = os.path.join(oracle, "qext" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    for line in CONFIGS:
        f = line.split()
        pcm = os.path.join(work, f[1] + ".pcm")
        if not os.path.exists(pcm):
            subprocess.check_call([sys.executable, "-I", os.path.join(here, "gen.py"), vec_dir, f[1], pcm])
        bit = os.path.join(work, f[0] + ".bit")
        info = subprocess.run([harness, "enc", pcm, bit] + f[2:11], check=True, capture_output=True,
                              text=True).stdout
        fields = dict(kv.split("=") for kv in info.split())
        rate = int(f[2])
        layout = "s" if f[4] == "s" else fields["streams"] + "," + fields["coupled"] + "," + fields["mapping"]
        digests = [sha(bit)]
        for spec, loss, ignore in DECODES if f[4] == "s" else MS_DECODES:
            out_rate = rate if spec == "same" else (48000 if rate == 96000 else 96000) if spec == "other" else int(spec)
            out = os.path.join(work, "%s_%d_%d_%d.f32" % (f[0], out_rate, loss, ignore))
            subprocess.run([harness, "dec", bit, out, str(out_rate), f[3], layout, str(loss), str(ignore)],
                           check=True, capture_output=True)
            digests.append(sha(out))
        print('"%s %s",' % (line, " ".join(digests)))
    for v in range(1, 13):
        for rate, channels, loss in VECTORS:
            out = os.path.join(work, "v%02d_%d_%d_%d.f32" % (v, rate, channels, loss))
            subprocess.run([harness, "dec", os.path.join(vec_dir, "testvector%02d.bit" % v), out, str(rate),
                            str(channels), "s", str(loss), "0"], check=True, capture_output=True)
            print('"%02d %d %d %d %s",' % (v, rate, channels, loss, sha(out)))


main()

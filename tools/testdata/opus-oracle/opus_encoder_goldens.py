"""Runs the encoder harness (msenc.c) on the configurations of OpusEncoderGoldenTest and prints its GOLDENS.

Usage: python -I tools/testdata/opus-oracle/opus_encoder_goldens.py <vector dir> <oracle dir> <work dir>

<vector dir> is the unpacked RFC 8251 test vectors, <oracle dir> holds msenc, <work dir> receives the inputs (gen.py)
and bitstreams. Each line: name, input, rate, channels, application, bitrate, mode, complexity, frame duration in us,
signal, maximum bandwidth, then the SHA-256 of the single-stream opus_encode_float bitstream in opus_demo form.
"""
import hashlib
import os
import subprocess
import sys

CONFIGS = [
    "voicenote speech16k 16000 1 voip 16000 vbr 10 20000 auto auto",
    "music128 music48k 48000 2 audio 128000 vbr 10 20000 auto auto",
    "music96 music48k 48000 2 audio 96000 vbr 10 20000 auto auto",
    "lowdelay32 music48k_mono 48000 1 lowdelay 32000 vbr 10 20000 auto auto",
    "hybrid32 speech48k 48000 1 voip 32000 vbr 10 20000 auto auto",
    "hybrid_stereo48 music48k 48000 2 audio 48000 vbr 10 20000 auto auto",
    "cbr24 speech16k 16000 1 voip 24000 cbr 5 20000 auto auto",
    "cvbr64 music48k 48000 2 audio 64000 cvbr 8 10000 auto auto",
    "silk60 speech16k 16000 1 voip 12000 vbr 10 60000 auto auto",
    "celt40 music48k 48000 2 audio 96000 vbr 10 40000 auto auto",
    "celt2_5 music48k 48000 2 audio 128000 vbr 10 2500 auto auto",
    "lowdelay5 speech48k 48000 1 lowdelay 64000 cbr 10 5000 auto auto",
    "c0 speech24k 24000 1 voip 20000 vbr 0 20000 auto auto",
    "c3 speech24k 24000 1 voip 20000 vbr 3 20000 auto auto",
    "c6 speech24k 24000 1 voip 20000 vbr 6 20000 auto auto",
    "nb8k speech8k 8000 1 voip 8000 vbr 10 20000 auto auto",
    "mb12k speech12k 12000 1 voip 12000 vbr 10 20000 auto auto",
    "silk120 speech16k 16000 1 voip 16000 vbr 10 120000 auto auto",
    "silk100 speech16k 16000 1 voip 16000 vbr 10 100000 auto auto",
    "stereo16k speech16k_stereo 16000 2 voip 24000 vbr 10 20000 auto auto",
    "music_wb music48k 48000 2 audio 64000 vbr 10 20000 music wb",
    "voice_hint music48k_mono 48000 1 audio 24000 vbr 9 20000 voice auto",
    "mixed_audio32 mixed48k 48000 1 audio 32000 vbr 10 20000 auto auto",
    "mixed_voip24 mixed48k 48000 1 voip 24000 vbr 10 20000 auto auto",
    "mixed_stereo40 mixed48k_stereo 48000 2 audio 40000 vbr 10 20000 auto auto",
    "mixed_audio20_10ms mixed48k 48000 1 audio 20000 vbr 10 10000 auto auto",
    "alt_audio32 alt48k 48000 1 audio 32000 vbr 10 20000 auto auto",
    "alt_voip24_10ms alt48k 48000 1 voip 24000 vbr 10 10000 auto auto",
    "alt_voicenote alt16k 16000 1 voip 16000 vbr 10 20000 auto auto",
    "alt_stereo48 alt48k_stereo 48000 2 audio 48000 vbr 10 20000 auto auto",
    "alt_cbr40 alt48k 48000 1 audio 40000 cbr 10 20000 auto auto",
    "alt_audio32_60ms alt48k 48000 1 audio 32000 vbr 10 60000 auto auto",
    "silk16 speech16k 16000 1 silk 16000 vbr 10 20000 auto auto",
    "silk_mixed_stereo mixed48k_stereo 48000 2 silk 32000 vbr 10 20000 auto auto",
    "silk_alt60 alt48k 48000 1 silk 24000 vbr 10 60000 auto auto",
    "silk_cbr10 speech24k 24000 1 silk 20000 cbr 8 10000 auto auto",
    "silk_music120 music48k_mono 48000 1 silk 12000 vbr 10 120000 auto auto",
    "celt_music music48k 48000 2 celt 96000 vbr 10 20000 auto auto",
    "celt_cbr5 speech48k 48000 1 celt 48000 cbr 10 5000 auto auto",
    "celt_alt40 alt48k 48000 1 celt 32000 vbr 10 40000 auto auto",
]


def main():
    vec_dir, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    here = os.path.dirname(os.path.abspath(__file__))
    msenc = os.path.join(oracle, "msenc" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    for line in CONFIGS:
        f = line.split()
        pcm = os.path.join(work, f[1] + ".pcm")
        if not os.path.exists(pcm):
            subprocess.check_call([sys.executable, "-I", os.path.join(here, "gen.py"), vec_dir, f[1], pcm])
        bit = os.path.join(work, f[0] + ".bit")
        subprocess.run([msenc, pcm, bit, f[2], f[3], "s", f[4], f[5], f[6], f[7], f[8], f[9], f[10], "0", "0", "0",
                        "0"], check=True, capture_output=True)
        print('"%s %s",' % (line, hashlib.sha256(open(bit, "rb").read()).hexdigest()))


main()

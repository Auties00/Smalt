"""Runs the SILK harnesses (silkdec.c, silkenc.c) and prints the goldens of the SILK tests.

Usage: python -I tools/testdata/opus-oracle/silk_goldens.py <dec|rfc|enc> <oracle dir> <work dir> [<vector dir>]

dec: silk-golden.txt of SilkDecoderGoldenTest. The streams are the .bit fixtures next to it
     (audio/src/test/resources/.../opus/internal/silk); each line: stream, API rate, API channels, loss period, fec,
     the number of final-range mismatches silkdec reports and the SHA-256 of its int16 output.
rfc: the CsvSource of SilkRfcVectorsTest (needs <vector dir>, the unpacked RFC 8251 test vectors): vector, API rate,
     API channels and the SHA-256 of the int16 output; silkdec must report no final-range mismatch.
enc: the GOLDEN entries of SilkEncoderBitExactTest: the configuration name and the SHA-256 of the silkenc stream.
"""
import hashlib
import os
import subprocess
import sys

STREAMS = ["bw_concat", "mb_mono_10", "mb_mono_20", "mb_stereo_60_fec", "mono_switch", "nb_mono_20", "nb_stereo_10",
           "stereo_switch", "wb_dtx", "wb_fec", "wb_mono_20", "wb_mono_40", "wb_mono_60_fec", "wb_stereo_20"]
RATES = [8000, 12000, 16000, 24000, 48000]
LOSS = [(0, 0), (5, 0), (4, 1)]


def c(api_fs, ch_api, ch_int, max_int, min_int, desired, payload_ms, bitrate, complexity, cbr, dtx, fec, loss, prefill,
      activity, schedule=0, signal=0):
    return [api_fs, ch_api, ch_int, max_int, min_int, desired, payload_ms, bitrate, complexity, cbr, dtx, fec, loss,
            prefill, activity, schedule, signal]


def encoder_configs():
    """SilkEncoderBitExactTest.buildConfigs"""
    configs = [c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 0, 0, 0, 0, 0, 0),
               c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 0, 0, 0, 0, 0, 1)]
    configs += [c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, cx, 0, 0, 0, 0, 0, 0) for cx in range(10)]
    configs += [c(8000, 1, 1, 8000, 8000, 8000, 20, 8000, 10, 0, 0, 0, 0, 0, 0),
                c(12000, 1, 1, 12000, 8000, 12000, 20, 12000, 5, 0, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 10, 16000, 10, 0, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 40, 16000, 10, 0, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 60, 16000, 10, 0, 0, 0, 0, 0, 0),
                c(12000, 1, 1, 12000, 8000, 12000, 10, 10000, 7, 0, 0, 0, 0, 0, 0),
                c(24000, 1, 1, 16000, 8000, 16000, 40, 20000, 8, 0, 0, 0, 0, 0, 0),
                c(24000, 1, 1, 16000, 8000, 12000, 20, 14000, 10, 0, 0, 0, 0, 0, 0),
                c(24000, 2, 2, 16000, 8000, 16000, 20, 24000, 6, 0, 0, 0, 0, 0, 0),
                c(48000, 1, 1, 16000, 8000, 16000, 20, 24000, 8, 0, 0, 0, 0, 0, 0),
                c(48000, 2, 2, 16000, 8000, 16000, 20, 32000, 10, 0, 0, 0, 0, 0, 0),
                c(48000, 2, 1, 16000, 8000, 16000, 20, 20000, 10, 0, 0, 0, 0, 0, 0),
                c(16000, 2, 2, 16000, 8000, 16000, 40, 24000, 4, 0, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 1, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 6000, 10, 0, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 40000, 10, 0, 0, 0, 0, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 0, 1, 0, 0, 0, 1),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 20000, 10, 0, 0, 1, 10, 0, 0),
                c(48000, 2, 2, 16000, 8000, 16000, 60, 40000, 9, 0, 0, 1, 20, 0, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 0, 0, 0, 0, 1, 0),
                c(8000, 1, 1, 8000, 8000, 8000, 60, 7000, 2, 1, 0, 0, 0, 0, 0)]
    voice_note = [16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 0, 0, 0, 0, 0, 0]
    configs += [voice_note + [0, s] for s in range(1, 5)]
    configs += [c(48000, 2, 2, 16000, 8000, 16000, 20, 24000, 10, 0, 0, 1, 5, 0, 1, 1, 0),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 8, 0, 1, 1, 10, 0, 1, 1, 0),
                c(48000, 2, 2, 16000, 8000, 16000, 40, 32000, 7, 1, 0, 0, 0, 0, 0, 1, 1),
                c(24000, 1, 1, 16000, 8000, 16000, 10, 20000, 3, 0, 0, 0, 0, 0, 0, 1, 4),
                c(48000, 2, 1, 16000, 8000, 16000, 20, 12000, 10, 0, 0, 0, 0, 0, 0, 0, 2),
                c(8000, 1, 1, 8000, 8000, 8000, 20, 6000, 10, 1, 0, 0, 0, 0, 0, 0, 3)]
    configs += [voice_note + [0, s] for s in range(5, 9)]
    configs += [c(48000, 2, 2, 16000, 8000, 16000, 20, 32000, 10, 0, 1, 1, 10, 0, 0, 0, 5),
                c(24000, 1, 1, 16000, 8000, 16000, 60, 12000, 10, 1, 0, 0, 0, 0, 0, 0, 7),
                c(16000, 1, 1, 16000, 8000, 16000, 20, 16000, 10, 0, 1, 0, 0, 0, 0, 0, 8)]
    return configs


def name(f):
    """SilkEncoderHarness.Config.name"""
    api_fs, ch_api, ch_int, max_int, min_int, desired, ms, bitrate, cx, cbr, dtx, fec, loss, pre, act, sched, sig = f
    return ("%dHz_%dx%d_int%d-%d-%d_%dms_%dbps_c%d" % (api_fs, ch_api, ch_int, max_int, min_int, desired, ms, bitrate, cx)
            + ("_cbr" if cbr else "") + ("_dtx" if dtx else "") + ("_fec%d" % loss if fec else "")
            + ("_prefill" if pre else "") + ("_act" if act else "") + ("_sched" if sched else "")
            + ("_sig%d" % sig if sig else ""))


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def main():
    mode, oracle, work = sys.argv[1], sys.argv[2], sys.argv[3]
    exe = ".exe" if os.name == "nt" else ""
    here = os.path.dirname(os.path.abspath(__file__))
    fixtures = os.path.join(here, "..", "..", "..", "audio", "src", "test", "resources", "com", "github", "auties00",
                            "smalt", "audio", "opus", "internal", "silk")
    os.makedirs(work, exist_ok=True)
    if mode == "dec":
        for stream in STREAMS:
            for rate in RATES:
                for channels in (1, 2):
                    for period, fec in LOSS:
                        out = os.path.join(work, "%s_%d_%d_%d_%d.pcm" % (stream, rate, channels, period, fec))
                        mismatches = subprocess.check_output(
                            [os.path.join(oracle, "silkdec" + exe), os.path.join(fixtures, stream + ".bit"), out,
                             str(rate), str(channels), str(period), str(fec)], text=True).strip()
                        print(stream, rate, channels, period, fec, mismatches, sha(out))
    elif mode == "rfc":
        for vector in ("02", "03", "04"):
            for rate, channels in ((48000, 2), (48000, 1), (16000, 2), (16000, 1), (8000, 2), (8000, 1)):
                out = os.path.join(work, "rfc%s_%d_%d.pcm" % (vector, rate, channels))
                mismatches = subprocess.check_output(
                    [os.path.join(oracle, "silkdec" + exe), os.path.join(sys.argv[4], "testvector%s.bit" % vector),
                     out, str(rate), str(channels), "0", "0"], text=True).strip()
                if mismatches != "0":
                    raise SystemExit("final range mismatches in testvector" + vector)
                print('"%s,%d,%d,%s",' % (vector, rate, channels, sha(out)))
    else:
        for f in encoder_configs():
            out = os.path.join(work, name(f) + ".bin")
            subprocess.check_call([os.path.join(oracle, "silkenc" + exe), out] + [str(v) for v in f])
            print('Map.entry("%s",\n        "%s"),' % (name(f), sha(out)))


main()

"""Builds the libopus 1.6.1 reference harnesses behind the Opus goldens.

Usage: python -I tools/testdata/opus-oracle/build.py <work directory>

Downloads opus-1.6.1.tar.gz (pinned by SHA-256) into <work directory>/download, unpacks it there,
and compiles the float build without SIMD or FMA contraction (gcc, -O2 -ffp-contract=off) together
with each harness of the plain build into <work directory>/<harness>(.exe): msenc.c (encoder), msdec.c (lossy
multistream and projection decoder), vecdec.c (OpusDecoderGoldenTest), call.c (OpusCallGoldenTest), rtgold.c
(OpusRealtimeGoldenTest), celt.c (CeltGoldenTest, the CELT layer), silkdec.c and silkenc.c (the SILK tests), ext.c
(OpusExtensionsGoldenTest, the padding extensions and the repacketizer). It
then compiles a second build with the neural extensions (ENABLE_DEEP_PLC, ENABLE_DRED, ENABLE_OSCE, ENABLE_OSCE_BWE, the
sources of lpcnet_sources.mk) whose dnn/ files are compiled without the x86 SIMD macros, so that vec.h selects its generic C
code, and links it with dnn.c and dnnunit.c into <work directory>/dnn(.exe) and <work directory>/dnnunit(.exe). A third
build of the plain sources with ENABLE_QEXT (the quality extension of libopus 1.6, what --enable-qext configures) links
qext.c into <work directory>/qext(.exe). On Windows run it from an MSYS2 UCRT64 shell. The first two builds do not
enable ENABLE_QEXT, which changes the rounding of every CELT frame (see OpusQextGoldenTest), so the goldens of the
other tests come from a build without it.

The neural build takes two later fixes of libopus's bandwidth extension, which Smalt ports too: commit 228a0f8 (a
CELT-only frame sets the extended mode to OSCE_MODE_CELT_ONLY; 1.6.1 keeps the mode of the last SILK frame and skips
the CELT decode of the CELT-only frames after an extended one) and commit a186a19 (silk_reset_decoder resets the
extension and OPUS_RESET_STATE sets the previous extended mode to OSCE_MODE_CELT_ONLY). PATCHES inserts their lines
into copies of src/opus_decoder.c and silk/init_decoder.c under <work directory>/patched; neither changes a decoder
that does not enable OPUS_SET_OSCE_BWE.

The scripts next to this one run the harnesses and print the goldens in the form their tests hold them:
goldens.py (OpusMultistreamGoldenTest, OpusProjectionGoldenTest), opus_encoder_goldens.py, opus_decoder_goldens.py,
call_goldens.py, rt_goldens.py, traces.py (OpusPacketLossGoldenTest), downmix.py (OpusDownmixTest),
projfile_goldens.py (OpusProjectionGoldenTest.realFiles), celt_goldens.py, silk_goldens.py, dnn_goldens.py,
osce_goldens.py, qext_goldens.py (OpusQextGoldenTest), dnnunit (dnn-units.bin of OpusDnnUnitTest) and ext (its
output is the golden of OpusExtensionsGoldenTest: "ext 500").
"""
import hashlib
import os
import re
import subprocess
import sys
import tarfile
import urllib.request

URL = "https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz"
SHA256 = "6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1"

work = os.path.abspath(sys.argv[1])
here = os.path.dirname(os.path.abspath(__file__))
download = os.path.join(work, "download")
objects = os.path.join(work, "obj")
os.makedirs(download, exist_ok=True)
os.makedirs(objects, exist_ok=True)
tarball = os.path.join(download, "opus-1.6.1.tar.gz")
if not os.path.exists(tarball):
    urllib.request.urlretrieve(URL, tarball)
digest = hashlib.sha256(open(tarball, "rb").read()).hexdigest()
if digest != SHA256:
    raise SystemExit("opus-1.6.1.tar.gz has SHA-256 " + digest + ", expected " + SHA256)
src = os.path.join(download, "opus-1.6.1")
if not os.path.isdir(src):
    with tarfile.open(tarball) as archive:
        archive.extractall(download, filter="data")


def sources(mk, var):
    text = open(os.path.join(src, mk), encoding="utf-8").read()
    match = re.search(r"^" + var + r"\s*=\s*((?:.*\\\n)*.*)$", text, re.M)
    return [s for s in match.group(1).replace("\\\n", " ").split() if s.endswith(".c")]


files = (sources("celt_sources.mk", "CELT_SOURCES")
         + sources("silk_sources.mk", "SILK_SOURCES")
         + sources("silk_sources.mk", "SILK_SOURCES_FLOAT")
         + sources("opus_sources.mk", "OPUS_SOURCES")
         + sources("opus_sources.mk", "OPUS_SOURCES_FLOAT"))
flags = ["-O2", "-ffp-contract=off", "-fno-fast-math", "-msse2", "-mfpmath=sse", "-mno-fma",
         "-DOPUS_BUILD", "-DUSE_ALLOCA", "-DHAVE_LRINTF", "-DHAVE_LRINT", "-DNDEBUG",
         "-I" + os.path.join(src, "include"), "-I" + os.path.join(src, "celt"),
         "-I" + os.path.join(src, "silk"), "-I" + os.path.join(src, "silk", "float"),
         "-I" + os.path.join(src, "src"), "-I" + src]
compiled = []
for f in files:
    o = os.path.join(objects, f.replace("/", "_").replace(".c", ".o"))
    compiled.append(o)
    if not os.path.exists(o):
        subprocess.check_call(["gcc", "-c", os.path.join(src, f), "-o", o] + flags)
for harness in ("msenc", "msdec", "vecdec", "call", "rtgold", "celt", "silkdec", "silkenc", "ext"):
    exe = os.path.join(work, harness + ".exe" if os.name == "nt" else harness)
    subprocess.check_call(["gcc", os.path.join(here, harness + ".c"), "-o", exe] + flags + compiled + ["-lm"])
    print("built", exe)

# file: [(anchor, text inserted after it)], from libopus commits 228a0f8 and a186a19
PATCHES = {
    "src/opus_decoder.c": [
        ("""     if (pcm_too_small) {
        OPUS_COPY(pcm, pcm_silk, frame_size*st->channels);
     }
   }
""", """#ifdef ENABLE_OSCE_BWE
   else {
      st->DecControl.osce_extended_mode = OSCE_MODE_CELT_ONLY;
   }
#endif
"""),
        ("""      st->stream_channels = st->channels;
      st->frame_size = st->Fs/400;
""", """#ifdef ENABLE_OSCE_BWE
      st->DecControl.prev_osce_extended_mode = OSCE_MODE_CELT_ONLY;
#endif
"""),
    ],
    "silk/init_decoder.c": [
        ("""    osce_reset(&psDec->osce, OSCE_DEFAULT_METHOD);
""", """#ifdef ENABLE_OSCE_BWE
    osce_bwe_reset(&psDec->osce_bwe);
#endif
"""),
    ],
}
patched = {}
for name, edits in PATCHES.items():
    text = open(os.path.join(src, name), encoding="utf-8").read()
    for anchor, insert in edits:
        if text.count(anchor) != 1:
            raise SystemExit("patch anchor not found once in " + name)
        text = text.replace(anchor, anchor + insert)
    path = os.path.join(work, "patched", name)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    patched[name] = path

dnn_objects = os.path.join(work, "dnn-obj")
os.makedirs(dnn_objects, exist_ok=True)
dnn_files = (files + sources("lpcnet_sources.mk", "DEEP_PLC_SOURCES") + sources("lpcnet_sources.mk", "DRED_SOURCES")
             + sources("lpcnet_sources.mk", "OSCE_SOURCES"))
dnn_flags = flags + ["-DENABLE_DEEP_PLC", "-DENABLE_DRED", "-DENABLE_OSCE", "-DENABLE_OSCE_BWE", "-I" + os.path.join(src, "dnn")]
dnn_compiled = []
for f in dnn_files:
    o = os.path.join(dnn_objects, f.replace("/", "_").replace(".c", ".o"))
    dnn_compiled.append(o)
    if not os.path.exists(o):
        extra = ["-U__SSE__", "-U__SSE2__", "-U__AVX__", "-U__AVX2__", "-U__FMA__"] if f.startswith("dnn/") else []
        subprocess.check_call(["gcc", "-c", patched.get(f, os.path.join(src, f)), "-o", o] + dnn_flags + extra)
for harness in ("dnn", "dnnunit"):
    exe = os.path.join(work, harness + ".exe" if os.name == "nt" else harness)
    subprocess.check_call(["gcc", os.path.join(here, harness + ".c"), "-o", exe] + dnn_flags
                          + ["-U__SSE__", "-U__SSE2__", "-U__AVX__", "-U__AVX2__", "-U__FMA__"] + dnn_compiled
                          + ["-lm"])
    print("built", exe)

qext_objects = os.path.join(work, "qext-obj")
os.makedirs(qext_objects, exist_ok=True)
qext_flags = flags + ["-DENABLE_QEXT"]
qext_compiled = []
for f in files:
    o = os.path.join(qext_objects, f.replace("/", "_").replace(".c", ".o"))
    qext_compiled.append(o)
    if not os.path.exists(o):
        subprocess.check_call(["gcc", "-c", os.path.join(src, f), "-o", o] + qext_flags)
exe = os.path.join(work, "qext.exe" if os.name == "nt" else "qext")
subprocess.check_call(["gcc", os.path.join(here, "qext.c"), "-o", exe] + qext_flags + qext_compiled + ["-lm"])
print("built", exe)

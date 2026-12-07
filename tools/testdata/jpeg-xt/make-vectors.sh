#!/usr/bin/env bash
# Regenerates the JPEG XT vectors of smalt-image (jpegxt-*.jpg and their decoded jpegxt-*.pfm references) with the
# two reference implementations of JPEG XT that are under a permissive license, both published by ISO/IEC JTC 1/SC 29
# WG 1 at https://jpeg.org/jpegxt/software.html:
#   - jpeg_xt_b_trellis.zip: Trellis Management's ISO/IEC 18477-7 profile B encoder and decoder (BSD license),
#     SHA-256 39ff6b4de79ed05ad1412f1b1eccf7d811d8e44bcefed2240d827bdf2a31a991;
#   - jpeg_hdr_dolby_20160622.zip: Dolby Laboratories' ISO/IEC 18477-2 JPEG-HDR sample (BSD license),
#     SHA-256 ed793ee35c2df5509c6d9c2cb993aa487f0f2a5bf209a756149782faac5e7fec.
# Both are built against IJG libjpeg 6b (jpegsrc.v6b.tar.gz, IJG license, https://www.ijg.org/files/, SHA-256
# 75c3ec241e9996504fe02a9ed4d12f16b74ade713972f3db9e65ce95cd27e35d), the library the Trellis code names. The Dolby
# sample names IJG 8c instead; 6b is used for it too because 8c reconstructs subsampled chroma at full size with a
# scaled 16x16 inverse DCT instead of the triangle filter, an upsampling choice T.81 leaves open, while 6b upsamples
# as libjpeg-turbo does.
# One defect of the Trellis decoder is patched: xdp_decode leaves the size of the residual buffer uninitialized
# (hdr_image_mem->data_size, which it then increments), so the decoder fails on every file; the patch sets it to 0.
# Built with gcc (MSYS2 UCRT64 15.2 for the hosted files), -O2, no fast-math.
# Inputs: hdr-imagers-image1.hdr of the hosted test data, and PFM images written by this script.
# Usage: make-vectors.sh <directory holding the three archives> <hdr-imagers-image1.hdr> <output directory>
set -euo pipefail
ARCHIVES="$(cd "$1" && pwd)"
IMAGE1="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"
OUT="$(mkdir -p "$3" && cd "$3" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
check() {
    echo "$2  $ARCHIVES/$1" | sha256sum -c --quiet -
}
check jpeg_xt_b_trellis.zip 39ff6b4de79ed05ad1412f1b1eccf7d811d8e44bcefed2240d827bdf2a31a991
check jpeg_hdr_dolby_20160622.zip ed793ee35c2df5509c6d9c2cb993aa487f0f2a5bf209a756149782faac5e7fec
check jpegsrc.v6b.tar.gz 75c3ec241e9996504fe02a9ed4d12f16b74ade713972f3db9e65ce95cd27e35d
cd "$WORK"
tar xzf "$ARCHIVES/jpegsrc.v6b.tar.gz"
unzip -q "$ARCHIVES/jpeg_xt_b_trellis.zip" -d trellis
unzip -q "$ARCHIVES/jpeg_hdr_dolby_20160622.zip" -d dolby

# IJG libjpeg 6b
cp jpeg-6b/jconfig.doc jpeg-6b/jconfig.h
(cd jpeg-6b && for f in jcapimin jcapistd jccoefct jccolor jcdctmgr jchuff jcinit jcmainct jcmarker jcmaster \
    jcomapi jcparam jcphuff jcprepct jcsample jctrans jdapimin jdapistd jdatadst jdatasrc jdcoefct jdcolor jddctmgr \
    jdhuff jdinput jdmainct jdmarker jdmaster jdmerge jdphuff jdpostct jdsample jdtrans jerror jfdctflt jfdctfst \
    jfdctint jidctflt jidctfst jidctint jidctred jquant1 jquant2 jutils jmemmgr jmemnobs; do
    gcc -O2 -w -c "$f.c" -o "$f.o"; done && ar rcs libjpeg.a ./*.o)

# Trellis profile B
B=trellis/JpegXT_profb_v1
rm -rf "$B/jpeg"
cp -r jpeg-6b "$B/jpeg"
sed -i 's/    hdr_image_mem->grayscale=grayscale;/    hdr_image_mem->grayscale=grayscale;\n    hdr_image_mem->data_size=0;/' \
    "$B/xdp_format/decoder.c"
mkdir -p "$B/obj"
for f in "$B"/main.c "$B"/common/*.c "$B"/xdp_format/*.c; do
    gcc -O2 -w -DUNIX -DDONT_USE_PNG -I"$B/common" -I"$B/xdp_format" -c "$f" -o "$B/obj/$(basename "$f" .c).o"
done
gcc "$B"/obj/*.o "$B/jpeg/libjpeg.a" -lm -o "$WORK/xdp_jpeg"

# Dolby JPEG-HDR
D=dolby/jpghdr_sample
mkdir -p "$D/obj"
INC="-I$D/JPEG_HDR/include -Ijpeg-6b -I$D/sample"
for f in "$D"/JPEG_HDR/src/*.c "$D"/sample/tonemap.c; do
    gcc -O2 -w $INC -c "$f" -o "$D/obj/$(basename "$f" .c).o"
done
for f in "$D"/sample/*.cpp; do
    g++ -O2 -w $INC -include string -c "$f" -o "$D/obj/$(basename "$f" .cpp).o"
done
g++ "$D"/obj/*.o jpeg-6b/libjpeg.a -o "$WORK/jpghdr"

# inputs: a smooth gray ramp, and color noise over twelve stops whose residual needs several APP11 segments
python -I - <<'PY'
import math, random, struct
def pfm(name, width, height, channels, pixel):
    data = bytearray((("PF" if channels == 3 else "Pf") + "\n%d %d\n-1.0\n" % (width, height)).encode())
    for y in range(height):
        for x in range(width):
            data += struct.pack("<" + "f" * channels, *pixel(x, y)[:channels])
    open(name, "wb").write(data)
pfm("gray.pfm", 97, 61, 1, lambda x, y: [math.exp(x / 97 * 12 - 6) * (1 + 0.5 * math.sin(y * 0.07 + x * 0.031))])
random.seed(7)
def noise(x, y):
    v = math.exp(x / 320 * 10 - 5) * (0.2 + random.random())
    return [v * random.random(), v * random.random(), v * random.random()]
pfm("noise.pfm", 320, 240, 3, noise)
PY
cp "$IMAGE1" image1.hdr
cat > dolby-420.json <<'JSON'
{ "base_quality" : 80, "base_subsampling" : 420, "subband_quality" : 75, "subband_subsampling" : 420, "predictive_coding" : 0 }
JSON
cat > dolby-max.json <<'JSON'
{ "base_quality" : 95, "base_subsampling" : 420, "subband_quality" : 100, "subband_subsampling" : 444 }
JSON

# name|encoder|switches|input
CASES="b-default|xdp|-q 90 -Q 95|image1.hdr
b-reinhard-422|xdp|-tmo 1 -ls 1 -hs 0 -srgb|image1.hdr
b-xyz|xdp|-xyz|image1.hdr
b-rcenter-xyz|xdp|-rcenter -xyz -resi_no_xyz -lg 2.2 -ls 2|image1.hdr
b-gray|xdp|-tmo 1|gray.pfm
b-noise|xdp|-q 100 -Q 100 -tmo 1|noise.pfm
hdr-default|dolby||image1.hdr
hdr-420|dolby|-P dolby-420.json|image1.hdr
hdr-gray|dolby||gray.pfm
hdr-noise|dolby|-P dolby-max.json|noise.pfm"
while IFS='|' read -r name encoder switches input; do
    if [ "$encoder" = xdp ]; then
        # shellcheck disable=SC2086
        "$WORK/xdp_jpeg" e $switches "$input" "$OUT/jpegxt-$name.jpg" > /dev/null
        "$WORK/xdp_jpeg" d "$OUT/jpegxt-$name.jpg" "$OUT/jpegxt-$name.pfm" > /dev/null
    else
        # shellcheck disable=SC2086
        "$WORK/jpghdr" $switches "$input" "$OUT/jpegxt-$name.jpg" > /dev/null
        "$WORK/jpghdr" "$OUT/jpegxt-$name.jpg" "$OUT/jpegxt-$name.pfm" > /dev/null
    fi
done <<< "$CASES"

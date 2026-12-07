#!/bin/sh
# Writes the smalt-mkvcodec-* and smalt-kate-* vectors of the containers area: Matroska files of the codec
# identifiers of the registry that FFmpeg and MKVToolNix write (A_MLP, A_TTA1, A_REAL/14_4, A_REAL/LPCJ, V_REAL/RV10,
# V_REAL/RV20, S_TEXT/USF, S_KATE), Ogg Kate streams, and a file with TagBinary values. Every input is synthetic (lavfi
# test signals) or a text of this directory, except kate-granule, which encodes libkate's own example
# examples/kate/granule.kate (BSD-3-Clause).
#
# Tools, run as black boxes: FFmpeg 8.0.1 (MSYS2 UCRT64 build), MKVToolNix 102.0 (tools/testdata/oracles.tsv) and
# kateenc of libkate 0.4.1 (https://downloads.xiph.org/releases/kate/libkate-0.4.1.tar.gz, sha256
# c40e81d5866c3d4bf744e76ce0068d8f388f0e25f7e258ce0c8e76d7adc87b68, BSD-3-Clause), built with its configure script
# (--disable-shared) against libogg. mkvmerge stamps the files with the time it writes them, so a rerun gives other
# bytes; the tests read the hosted files.
#
# usage: make-vectors.sh OUTPUT_DIRECTORY KATEENC LIBKATE_SOURCE_DIRECTORY
set -eu
out=$1
kateenc=$2
libkate=$3
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$out"
cd "$out"

ffmpeg -v error -y -f lavfi -i sine=r=48000:d=1 -ac 2 -c:a mlp -strict -2 smalt-mkvcodec-mlp.mkv
ffmpeg -v error -y -f lavfi -i sine=r=44100:d=1 -ac 2 -c:a tta smalt-mkvcodec-tta.mkv
ffmpeg -v error -y -f lavfi -i sine=r=8000:d=1 -ac 1 -c:a real_144 smalt-mkvcodec-ra144.mkv

# FFmpeg's Matroska muxer does not write RealVideo, so mkvmerge remuxes FFmpeg's RealMedia files
ffmpeg -v error -y -f lavfi -i testsrc=size=176x144:rate=10:duration=1 -f lavfi -i sine=r=8000:d=1 -ac 1 \
    -c:v rv20 -c:a real_144 real.rm
ffmpeg -v error -y -f lavfi -i testsrc=size=176x144:rate=10:duration=1 -c:v rv10 rv10.rm
mkvmerge -q -o smalt-mkvcodec-rv20-lpcj.mkv real.rm
mkvmerge -q -o smalt-mkvcodec-rv10.mkv rv10.rm

mkvmerge -q -o smalt-mkvcodec-usf.mkv "$here/sample.usf"

"$kateenc" -t srt -c SUB -l en -o smalt-kate-srt.ogg "$here/sample.srt"
mkvmerge -q -o smalt-kate-srt.mkv smalt-kate-srt.ogg
"$kateenc" -t kate -o smalt-kate-granule.ogg "$libkate/examples/kate/granule.kate"
mkvmerge -q -o smalt-kate-granule.mkv smalt-kate-granule.ogg

mkvmerge -q -o smalt-mkvcodec-tagbinary.mkv --global-tags "$here/tags.xml" --tags "0:$here/track-tags.xml" \
    smalt-mkvcodec-tta.mkv

rm -f real.rm rv10.rm

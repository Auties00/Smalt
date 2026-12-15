#!/usr/bin/env bash
# Builds the FFmpeg that tools/readme/stillimage_bench.py compares Smalt with, on Linux, from pinned source releases:
# FFmpeg 7.1 (the version of the README's still image rows) with libwebp 1.6.0 (the version tools/testdata/oracles.tsv
# and tools/testdata/ffmpeg-oracle/build.py pin) and zlib 1.3.1, both static, and no other external library
# (--disable-autodetect). Every download is checked against its SHA-256. The prefix gets bin/ffmpeg and versions.tsv,
# which names the versions for the benchmark's summary. The test oracle (ffmpeg-oracle/build.py) is 8.0.3 and carries
# every library the tests need, so it is not this build.
#
# Usage: tools/readme/ffmpeg-7.1.sh PREFIX [JOBS]
# Needs a C compiler, make, nasm, curl and pkg-config. A prefix whose .build-sha256 matches this script is kept as is,
# so a cache keyed by the script's hash holds the build. FFmpeg's sources are compiled, never read.
set -euo pipefail

prefix="${1:?usage: ffmpeg-7.1.sh PREFIX [JOBS]}"
jobs="${2:-$(nproc)}"
self="$(sha256sum "$0" | cut -d' ' -f1)"
if [ -x "$prefix/bin/ffmpeg" ] && [ "$(cat "$prefix/.build-sha256" 2>/dev/null)" = "$self" ]; then
  echo "ffmpeg-7.1.sh: $prefix is up to date"
  exit 0
fi

# name version URL SHA-256
sources=(
  "zlib 1.3.1 https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz 9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23"
  "libwebp 1.6.0 https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-1.6.0.tar.gz e4ab7009bf0629fd11982d4c2aa83964cf244cffba7347ecd39019a9e38c4564"
  "ffmpeg 7.1 https://ffmpeg.org/releases/ffmpeg-7.1.tar.xz 40973d44970dbc83ef302b0609f2e74982be2d85916dd2ee7472d30678a7abe6"
)

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
rm -rf "$prefix"
mkdir -p "$prefix"
prefix="$(cd "$prefix" && pwd)"

for entry in "${sources[@]}"; do
  read -r name version url sha <<< "$entry"
  archive="$work/$(basename "$url")"
  curl -fsSL --retry 5 --retry-delay 10 -o "$archive" "$url"
  echo "$sha  $archive" | sha256sum -c -
  tar -xf "$archive" -C "$work"
done

export PKG_CONFIG_PATH="$prefix/lib/pkgconfig"

(cd "$work/zlib-1.3.1" && ./configure --static --prefix="$prefix" && make -j"$jobs" && make install)

(cd "$work/libwebp-1.6.0" \
  && ./configure --prefix="$prefix" --disable-shared --enable-static --disable-png --disable-jpeg --disable-tiff \
       --disable-gif --disable-wic --disable-gl --disable-sdl \
  && make -j"$jobs" && make install)

# zlib is found through the prefix's headers and libz.a (FFmpeg's configure does not use pkg-config for it).
(cd "$work/ffmpeg-7.1" \
  && ./configure --prefix="$prefix" --pkg-config-flags=--static --extra-cflags="-I$prefix/include" \
       --extra-ldflags="-L$prefix/lib" --disable-autodetect --disable-doc --disable-debug --disable-ffplay \
       --disable-network --enable-zlib --enable-libwebp \
  && make -j"$jobs" && make install)

# grep reads every line (no -q), so that ffmpeg never writes into a closed pipe under pipefail
if ! "$prefix/bin/ffmpeg" -hide_banner -encoders | grep ' libwebp ' > /dev/null; then
  echo "ffmpeg-7.1.sh: the build has no libwebp encoder"
  exit 1
fi
{
  for entry in "${sources[@]}"; do
    read -r name version _ <<< "$entry"
    printf '%s\t%s\n' "$name" "$version"
  done
  printf 'cc\t%s\n' "$(cc --version | head -n 1)"
} > "$prefix/versions.tsv"
echo "$self" > "$prefix/.build-sha256"
echo "ffmpeg-7.1.sh: built $("$prefix/bin/ffmpeg" -hide_banner -version | head -n 1) into $prefix"

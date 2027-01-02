# Builds, once, the tools of the harness that the oracle action does not have or has without what a check needs: the pinned
# ffmpeg with drawtext, soxr and JPEG XL, GPAC 26.07 (the pinned version of Windows) and ImageMagick 7. Result: ~/harness-tools/bin
# (3: libopus without its detection of the processor and without intrinsics, as the recipe of the repository has it)
set -ex; T=$HOME/harness-tools; mkdir -p $T/bin "$HOME/build"; bash .github/scripts/apt-ubuntu-only.sh || true
sudo apt-get update -qq; sudo apt-get install -y -qq libfreetype-dev libharfbuzz-dev libsoxr-dev libjxl-dev libhwy-dev libbrotli-dev liblcms2-dev zlib1g-dev pkg-config nasm yasm cmake ninja-build > /dev/null
cp -r tools/testdata/ffmpeg-oracle "$HOME/build/recipe"
python3 - "$HOME/build/recipe/build.py" <<'P'
import sys
t = open(sys.argv[1]).read()
assert t.count("'libzimg', 'libxml2']") == 1
assert t.count('8.0.3') == 3 and t.count('6136812ea6d4e68bdba27e33c2a94382711cdf4f8602ffef056ff792bd6f9818') == 1
# 8.0.1: the version this setup was measured with; the launcher of tools.sh is needed with it too
t = t.replace('8.0.3', '8.0.1').replace('6136812ea6d4e68bdba27e33c2a94382711cdf4f8602ffef056ff792bd6f9818', '05ee0b03119b45c0bdb4df654b96802e909e0a752f72e4fe3794f487229e5a41')
open(sys.argv[1], 'w').write(t.replace("'libzimg', 'libxml2']", "'libzimg', 'libxml2', 'libfreetype', 'libharfbuzz', 'libsoxr', 'libjxl']"))
P
( cd "$HOME/build"; curl -fsSL --retry 5 -o gpac.tgz https://codeload.github.com/gpac/gpac/tar.gz/a07cbfff238a331233e11e916f9fb185d5da8604; mkdir gpac; tar -xzf gpac.tgz -C gpac --strip-components=1; cd gpac
  ./configure --static-bin > configure.log || { tail -30 configure.log; exit 1; }; make -j4 > make.log 2>&1 || { tail -30 make.log; exit 1; }; cp bin/gcc/MP4Box bin/gcc/gpac $T/bin/ )
( cd "$HOME/build"; curl -fsSL --retry 5 -o magick https://github.com/ImageMagick/ImageMagick/releases/download/7.1.2-39/ImageMagick-7.1.2-39-x86_64.AppImage; echo "ac41264692adfcb9745cf8d4ef3d0bda0434f1dd7171b86dfad606eb7c787ea1  magick" | sha256sum -c -
  chmod +x magick; ./magick --appimage-extract > /dev/null; mv squashfs-root $T/imagemagick; printf '#!/bin/bash\nexec "$HOME/harness-tools/imagemagick/AppRun" "$@"\n' > $T/bin/magick; chmod +x $T/bin/magick )
python3 "$HOME/build/recipe/build.py" --prefix "$HOME/build/ffmpeg" > "$HOME/build/ffmpeg.log" 2>&1 || { tail -60 "$HOME/build/ffmpeg.log"; exit 1; }
cp "$HOME/build/ffmpeg/bin/ffmpeg" "$HOME/build/ffmpeg/bin/ffprobe" $T/bin/
$T/bin/ffmpeg -version | head -1; $T/bin/ffmpeg -hide_banner -filters 2>/dev/null | grep drawtext; $T/bin/MP4Box -version 2>&1 | head -1; $T/bin/magick -version | head -1; du -sh $T

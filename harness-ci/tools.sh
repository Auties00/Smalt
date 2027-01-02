# The outside tools of the checks that tools/testdata/oracles.tsv does not pin. A tool that cannot be had fails nothing here:
# the cases that need it say so in their report.
[ "$RUNNER_OS" = Linux ] || exit 0
sudo apt-get update -qq || true
sudo apt-get install -y -qq libfreetype6 libharfbuzz0b libsoxr0 "libjxl0.7" liblcms2-2 libgomp1 > /dev/null || true
for package in x264 lame exiv2 libavif-bin libheif-examples libheif-plugin-x265 libio-compress-brotli-perl; do sudo apt-get install -y -qq "$package" > /dev/null || echo "::warning::no $package"; done
python -m pip install --quiet mutagen==1.47.0 || echo "::warning::no mutagen"
mkdir -p "$HOME/names"
# ffmpeg looks for the segments of a DASH manifest at a wrong place when the manifest's path is relative: it gets the whole path
for tool in ffmpeg ffprobe; do cat > "$HOME/names/$tool" <<'L'
#!/bin/bash
a=(); for x in "$@"; do case "$x" in *://*|/*|file:*|-*) ;; *.mpd) [ -f "$x" ] && x="$PWD/$x" ;; esac; a+=("$x"); done
exec "$HOME/harness-tools/bin/${0##*/}" "${a[@]}"
L
done
chmod +x "$HOME"/names/*; { echo "$HOME/harness-tools/bin"; echo "$HOME/names"; } >> "$GITHUB_PATH"; echo "$HOME/xaac-tools" >> "$GITHUB_PATH"; PATH="$HOME/xaac-tools:$PATH"; PATH="$HOME/names:$HOME/harness-tools/bin:$PATH"
for tool in magick lame x264 lame exiv2 avifenc heif-enc ssimulacra2 MP4Box gpac mkvmerge xaacdec heif-dec avifdec djxl dwebp webpmux djpeg tiff2rgba smalt-pngdump magick; do echo "$tool: $(command -v $tool || echo missing)"; done
ffmpeg -hide_banner -version | head -1; ffmpeg -hide_banner -filters 2>/dev/null | grep -c drawtext; MP4Box -version 2>&1 | head -1; magick -version | head -1
# records the lines that the cases reach
curl -fsSL --retry 5 -o "$HOME/recorder.jar" https://repo1.maven.org/maven2/org/jacoco/org.jacoco.agent/0.8.15/org.jacoco.agent-0.8.15-runtime.jar && echo "fb5b0036a0899ea97edfa0fc2c7985b55f3f7c5695028163e5e60d4f3cf6075d  $HOME/recorder.jar" | sha256sum -c - || rm -f "$HOME/recorder.jar"
# MP4Box of the distribution refuses every MP4 whose channel layout lists its speakers: without the built one no result counts
case "$(MP4Box -version 2>&1 | head -1)" in *"version 26.07"*) ;; *) echo "::error::MP4Box is $(command -v MP4Box) and not 26.07"; exit 1;; esac

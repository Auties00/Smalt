# The outside tools of the checks that tools/testdata/oracles.tsv does not pin. A tool that cannot be had fails nothing here:
# the cases that need it say so in their report.
[ "$RUNNER_OS" = Linux ] || exit 0
sudo apt-get update -qq || true
sudo apt-get install -y -qq libfreetype6 libharfbuzz0b libsoxr0 "libjxl0.7" liblcms2-2 libgomp1 > /dev/null || true
for package in x264 lame exiv2 libavif-bin libheif-examples libheif-plugin-x265 libio-compress-brotli-perl; do sudo apt-get install -y -qq "$package" > /dev/null || echo "::warning::no $package"; done
python -m pip install --quiet mutagen==1.47.0 || echo "::warning::no mutagen"
mkdir -p "$HOME/players/hlsjs" "$HOME/players/shaka"; cd "$HOME/players" || exit 0
get() { curl -fsSL --retry 5 -o "$1" "$2" && echo "$3  $1" | sha256sum -c -; }
get hls.zip https://github.com/video-dev/hls.js/releases/download/v1.7.5/release.zip d5449bfa250cd8d31ae9e64cc1f15f70a963aaf6c0b1a8018477c6bdacf22a65 && unzip -q hls.zip -d hlsjs || echo "::warning::no hls.js"
get shaka.tgz https://github.com/shaka-project/shaka-player/releases/download/v5.4.0/shaka-player-5.4.0.tgz e24b5edce3fa9628dd45d8937517301bdbbabbefe8eb978b943f2fd99b0d7204 && tar -xzf shaka.tgz -C shaka || echo "::warning::no Shaka Player"
echo "SMALT_HARNESS_PLAYERS=$HOME/players" >> "$GITHUB_ENV"
mkdir -p "$HOME/names"
# Chrome puts a socket into its folder for temporary files, whose path may not be longer than 107 characters
printf '#!/bin/bash\nexport TMPDIR=/tmp TMP=/tmp TEMP=/tmp\nexec /usr/bin/google-chrome "$@" 2> >(tee -a /tmp/chrome.log >&2)\n' > "$HOME/names/chrome"
# ffmpeg looks for the segments of a DASH manifest at a wrong place when the manifest's path is relative: it gets the whole path
for tool in ffmpeg ffprobe; do cat > "$HOME/names/$tool" <<'L'
#!/bin/bash
a=(); for x in "$@"; do case "$x" in *://*|/*|file:*|-*) ;; *.mpd) [ -f "$x" ] && x="$PWD/$x" ;; esac; a+=("$x"); done
exec "$HOME/harness-tools/bin/${0##*/}" "${a[@]}"
L
done
chmod +x "$HOME"/names/*; { echo "$HOME/harness-tools/bin"; echo "$HOME/names"; } >> "$GITHUB_PATH"; echo "SMALT_HARNESS_CHROME=$HOME/names/chrome" >> "$GITHUB_ENV"; PATH="$HOME/names:$HOME/harness-tools/bin:$PATH"
for tool in magick lame x264 lame exiv2 avifenc heif-enc ssimulacra2 mutagen-inspect google-chrome MP4Box mkvmerge x265; do echo "$tool: $(command -v $tool || echo missing)"; done
ffmpeg -hide_banner -version | head -1; ffmpeg -hide_banner -filters 2>/dev/null | grep -c drawtext; MP4Box -version 2>&1 | head -1; magick -version | head -1
# records the lines that the cases reach
curl -fsSL --retry 5 -o "$HOME/recorder.jar" https://repo1.maven.org/maven2/org/jacoco/org.jacoco.agent/0.8.15/org.jacoco.agent-0.8.15-runtime.jar && echo "fb5b0036a0899ea97edfa0fc2c7985b55f3f7c5695028163e5e60d4f3cf6075d  $HOME/recorder.jar" | sha256sum -c - || rm -f "$HOME/recorder.jar"

# What other programs do with a file that may not be written, on Linux: refuse, write into it, or put a new one in its place
t=$(mktemp -d); cd "$t" || exit 1
ffmpeg -v error -y -f lavfi -i testsrc=size=32x32 -frames:v 1 a.jpg; ffmpeg -v error -y -f lavfi -i anullsrc -t 0.2 a.mp3
chmod 444 a.jpg a.mp3; id -un
try() {
  f=$1; shift; i=$(stat -c %i "$f"); b=$(md5sum < "$f"); "$@" 2>&1 | tail -1
  echo "$* -> $(stat -c %A "$f"), $([ "$i" = "$(stat -c %i "$f")" ] && echo "the same file" || echo "a new file"), $([ "$b" = "$(md5sum < "$f")" ] && echo unchanged || echo changed)"
}
try a.jpg exiftool -ver
try a.jpg exiftool -overwrite_original -Comment=one a.jpg
try a.jpg exiftool -overwrite_original_in_place -Comment=two a.jpg
try a.jpg exiv2 -M "set Exif.Image.Artist x" a.jpg
try a.mp3 python -c "import mutagen.id3 as i; t = i.ID3(); t.add(i.TIT2(encoding=3, text='z')); t.save('a.mp3')"
try a.mp3 sed -i s/q/q/ a.mp3

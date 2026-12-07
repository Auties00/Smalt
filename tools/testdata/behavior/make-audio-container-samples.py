"""Writes the CAF samples of the I/O behavior harness.

ffmpeg 7.1 writes the CAF files (linear PCM, ALAC, Opus, IMA4) from its synthetic lavfi sources.

    python -I tools/testdata/behavior/make-audio-container-samples.py [samples directory]
"""
import os
import subprocess
import sys

SHORT = "anoisesrc=color=pink:amplitude=0.3:sample_rate=22050:seed=7:duration=0.6"


def ffmpeg(*arguments):
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-bitexact", *arguments], check=True)


def main():
    if len(sys.argv) > 1 and sys.argv[1].startswith('-'):
        sys.exit(__doc__ or 'usage: ' + sys.argv[0] + ' [path]')
    out = sys.argv[1] if len(sys.argv) > 1 else "core/src/test/resources/samples"
    os.makedirs(os.path.join(out, "caf"), exist_ok=True)
    ffmpeg("-f", "lavfi", "-i", SHORT, "-c:a", "pcm_s16be", "-ac", "2", os.path.join(out, "caf", "s16.caf"))
    ffmpeg("-f", "lavfi", "-i", SHORT, "-c:a", "alac", "-ac", "2", os.path.join(out, "caf", "alac.caf"))
    ffmpeg("-f", "lavfi", "-i", SHORT, "-ar", "48000", "-c:a", "libopus", "-b:a", "32k", "-ac", "1",
           os.path.join(out, "caf", "opus.caf"))
    ffmpeg("-f", "lavfi", "-i", SHORT, "-c:a", "adpcm_ima_qt", "-ac", "2", os.path.join(out, "caf", "ima4.caf"))


if __name__ == "__main__":
    main()

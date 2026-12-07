"""Assembles the image samples ffmpeg cannot write, from files ffmpeg wrote, following the published layouts.

    python -I assemble-samples.py gif-icc IN.gif PROFILE.icc OUT.gif

"gif-icc" inserts an ICCRGBG1 "012" application extension holding the profile (ICC.1 Annex B) right after the
logical screen descriptor and global color table.
"""
import sys


def gif_icc(arguments):
    source, profile, out = arguments
    data = open(source, "rb").read()
    icc = open(profile, "rb").read()
    packed = data[10]
    start = 13 + (3 * (2 << (packed & 7)) if packed & 0x80 else 0)
    extension = b"\x21\xff\x0bICCRGBG1012"
    for offset in range(0, len(icc), 255):
        block = icc[offset:offset + 255]
        extension += bytes([len(block)]) + block
    extension += b"\0"
    open(out, "wb").write(data[:start] + extension + data[start:])


def main():
    command = sys.argv[1]
    if command == "gif-icc":
        gif_icc(sys.argv[2:])
    else:
        raise SystemExit("unknown command " + command)


if __name__ == "__main__":
    main()

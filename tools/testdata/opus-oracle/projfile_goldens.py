"""Decodes the real mapping family 3 files of OpusProjectionGoldenTest.realFiles with msdec.c and prints its lines.

Usage: python -I tools/testdata/opus-oracle/projfile_goldens.py <oracle dir> <work dir> <file.opus>...

Each file is an Ogg Opus stream (the hosted vectors xiph-opus-slsgjkl-family3.opus and
xiph-opus-haydn-trio-family3.opus). Its packets are written in opus_demo form and decoded with "msdec ... proj" at
48 kHz with the OpusHead's demixing matrix and output gain, every packet untrimmed, float output. Each line: file name,
channels, streams, coupled streams, output gain, packet count, samples per channel and the SHA-256 of the output.
"""
import hashlib
import os
import struct
import subprocess
import sys


def ogg_packets(data):
    packets, current, pos = [], b"", 0
    while pos + 27 <= len(data):
        if data[pos:pos + 4] != b"OggS":
            raise SystemExit("not an Ogg page at %d" % pos)
        segments = data[pos + 26]
        table = data[pos + 27:pos + 27 + segments]
        body = pos + 27 + segments
        for lacing in table:
            current += data[body:body + lacing]
            body += lacing
            if lacing < 255:
                packets.append(current)
                current = b""
        pos = body
    return packets


def main():
    oracle, work = sys.argv[1], sys.argv[2]
    msdec = os.path.join(oracle, "msdec" + (".exe" if os.name == "nt" else ""))
    os.makedirs(work, exist_ok=True)
    for path in sys.argv[3:]:
        packets = ogg_packets(open(path, "rb").read())
        head, audio = packets[0], packets[2:]
        channels, gain, family = head[9], struct.unpack("<h", head[16:18])[0], head[18]
        if family != 3:
            raise SystemExit(path + " is not mapping family 3")
        streams, coupled, matrix = head[19], head[20], head[21:]
        name = os.path.basename(path)
        bit = os.path.join(work, name + ".bit")
        with open(bit, "wb") as f:
            for p in audio:
                f.write(struct.pack(">II", len(p), 0) + p)
        out = os.path.join(work, name + ".f32")
        subprocess.check_call([msdec, bit, out, "48000", str(channels), "proj", str(streams), str(coupled),
                               matrix.hex(), str(gain), "0", "0", "0", "f32"], stdout=subprocess.DEVNULL)
        data = open(out, "rb").read()
        print('"%s, %d, %d, %d, %d, %d, %d, %s",' % (name, channels, streams, coupled, gain, len(audio),
                                                     len(data) // 4 // channels, hashlib.sha256(data).hexdigest()))


main()

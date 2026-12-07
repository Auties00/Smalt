#!/usr/bin/env python3
"""Writes the DVB subtitle stream for the hard of hearing that smalt-core's TsDispositionTest reads.

The input is the hosted FATE sample fate-sub-dvbsubtest_filter.ts (an MPEG-2 video, MP3 and DVB subtitle program),
read from SMALT_TESTDATA (see tools/testdata/README.md); nothing is downloaded. Every program map section of the copy
has the subtitling_type of each entry of its DVB subtitling descriptors (ETSI EN 300 468 clause 6.2.41) moved from
the normal DVB subtitles 0x10-0x15 to the subtitles for the hard of hearing 0x20-0x25 (Table 26), and its CRC_32
recomputed; no other byte changes. The output is listed in the hosted data as
smalt-dvbsub-hard-of-hearing.ts:

    python -I tools/testdata/ts-dispositions/make-hard-of-hearing.py <output>
    python -I tools/testdata/testdata.py add containers <output> \
        "generated: tools/testdata/ts-dispositions/make-hard-of-hearing.py from the hosted fate-sub-dvbsubtest_filter.ts"
"""
import os
import sys

INPUT = 'fate-sub-dvbsubtest_filter.ts'
PACKET = 188


def crc32_mpeg(data):
    """The CRC_32 of ISO/IEC 13818-1 Annex A: polynomial 0x04C11DB7, initial value 0xFFFFFFFF, no reflection."""
    crc = 0xFFFFFFFF
    for byte in data:
        crc ^= byte << 24
        for _ in range(8):
            crc = ((crc << 1) ^ 0x04C11DB7) if crc & 0x80000000 else crc << 1
            crc &= 0xFFFFFFFF
    return crc


def section_start(packet):
    """Returns the index of the section that starts in a packet with payload_unit_start_indicator, or -1."""
    if packet[0] != 0x47 or not packet[1] & 0x40:
        return -1
    control = (packet[3] >> 4) & 3
    position = 4
    if control & 2:
        position += 1 + packet[4]
    if not control & 1 or position >= PACKET:
        return -1
    return position + 1 + packet[position]


def patch_pmt(packet, start):
    """Moves the subtitling types of a program map section held in one packet; returns the number of entries."""
    if packet[start] != 0x02:
        return 0
    length = ((packet[start + 1] & 0x0F) << 8) | packet[start + 2]
    end = start + 3 + length
    if end > PACKET:
        raise SystemExit('a program map section spans packets')
    position = start + 12 + (((packet[start + 10] & 0x0F) << 8) | packet[start + 11])
    patched = 0
    while position + 5 <= end - 4:
        info = ((packet[position + 3] & 0x0F) << 8) | packet[position + 4]
        descriptor = position + 5
        while descriptor + 2 <= position + 5 + info:
            tag, size = packet[descriptor], packet[descriptor + 1]
            if tag == 0x59:
                for entry in range(descriptor + 2, descriptor + 2 + size - 7, 8):
                    if 0x10 <= packet[entry + 3] <= 0x15:
                        packet[entry + 3] += 0x10
                        patched += 1
            descriptor += 2 + size
        position += 5 + info
    crc = crc32_mpeg(packet[start:end - 4])
    packet[end - 4:end] = crc.to_bytes(4, 'big')
    return patched


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    root = os.environ.get('SMALT_TESTDATA', os.path.join(os.path.expanduser('~'), '.smalt', 'testdata'))
    data = bytearray(open(os.path.join(root, 'vectors', INPUT), 'rb').read())
    pmt_pids = set()
    patched = 0
    for offset in range(0, len(data) - PACKET + 1, PACKET):
        packet = data[offset:offset + PACKET]
        pid = ((packet[1] & 0x1F) << 8) | packet[2]
        start = section_start(packet)
        if start < 0:
            continue
        if pid == 0 and packet[start] == 0x00:
            length = ((packet[start + 1] & 0x0F) << 8) | packet[start + 2]
            for entry in range(start + 8, start + 3 + length - 4, 4):
                if (packet[entry] << 8 | packet[entry + 1]) != 0:
                    pmt_pids.add(((packet[entry + 2] & 0x1F) << 8) | packet[entry + 3])
        elif pid in pmt_pids:
            patched += patch_pmt(packet, start)
            data[offset:offset + PACKET] = packet
    if not patched:
        raise SystemExit('no subtitling descriptor found')
    with open(sys.argv[1], 'wb') as output:
        output.write(data)
    print(f'{patched} subtitling descriptor entries moved to the hard of hearing types')


if __name__ == '__main__':
    main()

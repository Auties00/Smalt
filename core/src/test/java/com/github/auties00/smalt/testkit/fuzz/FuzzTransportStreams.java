package com.github.auties00.smalt.testkit.fuzz;

import java.util.HashSet;

/**
 * Reads the first program map tables of a transport stream (ISO/IEC 13818-1 section 2.4.4), without Smalt's demuxer, to
 * tell a track that a stream must know from one that a later table adds.
 */
final class FuzzTransportStreams {
    private static final int PACKET = 188;

    private FuzzTransportStreams() {
        throw new AssertionError();
    }

    /**
     * Returns whether the first map of a program lists an elementary stream.
     *
     * @param data the stream; one not of packets of 188 bytes from its start lists nothing
     * @param pid the PID of the elementary stream, which is the identifier of its track
     * @return {@code true} if a first map lists it
     */
    static boolean inFirstMap(byte[] data, int pid) {
        var maps = new HashSet<Integer>();
        var read = new HashSet<Integer>();
        for (var at = 0; at + PACKET <= data.length && data[at] == 0x47; at += PACKET) {
            var packetPid = (data[at + 1] & 0x1F) << 8 | data[at + 2] & 0xFF;
            if ((data[at + 1] & 0x40) == 0 || (data[at + 3] & 0x10) == 0 || packetPid != 0 && !maps.contains(packetPid)
                    || read.contains(packetPid)) {
                continue;
            }
            var body = at + 4 + ((data[at + 3] & 0x20) != 0 ? 1 + (data[at + 4] & 0xFF) : 0);
            if (body >= at + PACKET) {
                continue;
            }
            body += 1 + (data[body] & 0xFF);
            if (body + 12 > at + PACKET || (data[body] & 0xFF) != (packetPid == 0 ? 0 : 2)) {
                continue;
            }
            var end = Math.min(at + PACKET, body + 3 + ((data[body + 1] & 0xF) << 8 | data[body + 2] & 0xFF) - 4);
            read.add(packetPid);
            if (packetPid == 0) {
                for (var entry = body + 8; entry + 4 <= end; entry += 4) {
                    if (data[entry] != 0 || data[entry + 1] != 0) {
                        maps.add((data[entry + 2] & 0x1F) << 8 | data[entry + 3] & 0xFF);
                    }
                }
                continue;
            }
            var entry = body + 12 + ((data[body + 10] & 0xF) << 8 | data[body + 11] & 0xFF);
            while (entry + 5 <= end) {
                if (((data[entry + 1] & 0x1F) << 8 | data[entry + 2] & 0xFF) == pid) {
                    return true;
                }
                entry += 5 + ((data[entry + 3] & 0xF) << 8 | data[entry + 4] & 0xFF);
            }
        }
        return false;
    }
}

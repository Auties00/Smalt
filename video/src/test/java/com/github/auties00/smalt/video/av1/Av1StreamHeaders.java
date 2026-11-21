package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.video.av1.internal.BitReader;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Parses the OBUs of temporal units with the decoder's header parsers, for tests that check the
 * structure an encoder writes: the OBU types and layer ids, the sequence header and the parsed
 * frame headers, with the reference slots tracked as a decoder tracks them.
 */
final class Av1StreamHeaders {
    /**
     * One OBU of a temporal unit.
     *
     * @param type the OBU type
     * @param extension whether the OBU has an extension header
     * @param temporalId the temporal layer of the extension header, 0 without one
     * @param spatialId the spatial layer of the extension header, 0 without one
     * @param payload the payload bytes
     * @param frame the parsed frame header of a frame or frame header OBU, else {@code null}
     */
    record Unit(int type, boolean extension, int temporalId, int spatialId, byte[] payload, FrameHeader frame) {
    }

    /**
     * The last sequence header seen.
     */
    SequenceHeader seq;

    /**
     * The frame header of each reference slot.
     */
    private final FrameHeader[] refs = new FrameHeader[8];

    /**
     * Parses the OBUs of a temporal unit.
     *
     * @param data the temporal unit, OBUs with size fields
     * @return the OBUs, in order
     */
    List<Unit> parse(byte[] data) {
        var out = new ArrayList<Unit>();
        var pos = 0;
        while (pos < data.length) {
            var header = data[pos++] & 0xFF;
            var type = (header >> 3) & 15;
            var ext = (header & 4) != 0;
            var tid = 0;
            var sid = 0;
            if (ext) {
                var e = data[pos++] & 0xFF;
                tid = e >> 5;
                sid = (e >> 3) & 3;
            }
            long size = 0;
            for (var shift = 0; ; shift += 7) {
                var b = data[pos++] & 0xFF;
                size |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            var payload = Arrays.copyOfRange(data, pos, pos + (int) size);
            FrameHeader frame = null;
            var gb = new BitReader();
            gb.init(data, pos, (int) size);
            if (type == Obu.OBU_SEQ_HDR) {
                seq = new SequenceHeader();
                seq.parse(gb, false);
            } else if (type == Obu.OBU_FRAME || type == Obu.OBU_FRAME_HDR) {
                frame = new FrameHeader();
                frame.temporalId = tid;
                frame.spatialId = sid;
                if (!frame.parse(seq, gb, refs, true)) {
                    throw new AssertionError("unparsable frame header");
                }
                if (!frame.showExistingFrame) {
                    for (var r = 0; r < 8; r++) {
                        if ((frame.refreshFrameFlags & (1 << r)) != 0) {
                            refs[r] = frame;
                        }
                    }
                }
            }
            out.add(new Unit(type, ext, tid, sid, payload, frame));
            pos += (int) size;
        }
        return out;
    }

    /**
     * Returns the frames of a temporal unit.
     *
     * @param data the temporal unit
     * @return the frame and frame header OBUs, in order
     */
    List<Unit> frames(byte[] data) {
        return parse(data).stream().filter(u -> u.frame() != null).toList();
    }
}

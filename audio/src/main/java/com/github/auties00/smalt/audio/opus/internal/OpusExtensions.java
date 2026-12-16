/* Ports libopus 1.6.1 (src/extensions.c). Copyright Amazon; BSD 3-Clause License.
   Modified for Smalt. */
package com.github.auties00.smalt.audio.opus.internal;

import static com.github.auties00.smalt.audio.opus.internal.OpusDefines.OPUS_BAD_ARG;
import static com.github.auties00.smalt.audio.opus.internal.OpusDefines.OPUS_BUFFER_TOO_SMALL;
import static com.github.auties00.smalt.audio.opus.internal.OpusDefines.OPUS_INVALID_PACKET;

/**
 * Reads and writes the extensions that an Opus packet carries in its padding (the Opus extension mechanism of
 * libopus 1.6): a sequence of entries, each a header byte {@code (id << 1) | L} followed by its payload, where
 * id 0 is padding, id 1 a frame separator, id 2 repeats the extensions of the current frame in every later frame
 * ("Repeat These Extensions", their payloads following it), ids 3 to 31 carry at most one byte and ids 32 to 127
 * carry a payload whose length is coded with 255-continued bytes unless the entry is the last ({@code L = 0}).
 *
 * <p>The extensions of a padding area are read with an {@link Iterator}, which needs the number of frames of the
 * packet: a separator past the last frame makes the area invalid, and the repeats stop at the last frame. Lists of
 * extensions are parallel arrays: {@code ids}, {@code frames} (the 0-based frame the extension belongs to),
 * {@code offsets} (the index of the payload in its buffer) and {@code lengths}.
 */
public final class OpusExtensions {
    private OpusExtensions() {
        throw new AssertionError();
    }

    /**
     * One extension that an {@link Iterator} returns ({@code opus_extension_data}): its payload lies in the
     * iterator's buffer.
     */
    public static final class Extension {
        /**
         * The extension id, from 3 to 127.
         */
        public int id;

        /**
         * The 0-based frame the extension belongs to.
         */
        public int frame;

        /**
         * The index of the payload in the iterator's buffer.
         */
        public int offset;

        /**
         * The payload length.
         */
        public int length;

        /**
         * Creates an empty extension.
         */
        public Extension() {
        }
    }

    /**
     * Walks the extensions of a padding area in bitstream order, expanding the repeat indicators
     * ({@code OpusExtensionIterator}); because of the repeats the extensions do not necessarily come in frame order.
     */
    public static final class Iterator {
        private byte[] data;
        private int start;
        private int len;
        private int curr;
        private int currLen;
        private int repeat;
        private int lastLong;
        private int src;
        private int srcLen;
        private int repeatLen;
        private int trailingShortLen;
        private int nbFrames;
        private int frameMax;
        private int repeatFrame;
        private int currFrame;
        private int repeatL;

        /**
         * The position after the extension or payload the last skip passed, an output of {@link #skip} and
         * {@link #skipPayload}.
         */
        private int pos;

        /**
         * The header size of the extension or payload the last skip passed, an output of {@link #skip} and
         * {@link #skipPayload}.
         */
        private int headerSize;

        /**
         * The extension {@link #find} examines ({@code curr_ext}).
         */
        private final Extension current = new Extension();

        /**
         * Creates an iterator over no extensions.
         */
        public Iterator() {
        }

        /**
         * Starts iterating a padding area ({@code opus_extension_iterator_init}).
         *
         * @param data the buffer
         * @param offset the index of the padding area
         * @param len its length, at least 0
         * @param nbFrames the number of frames of the packet, from 0 to 48
         */
        public void init(byte[] data, int offset, int len, int nbFrames) {
            this.data = data;
            this.start = offset;
            this.len = len;
            this.nbFrames = nbFrames;
            this.frameMax = nbFrames;
            this.src = 0;
            this.srcLen = 0;
            this.repeatLen = 0;
            this.repeatL = 0;
            reset();
        }

        /**
         * Restarts the iteration from the first extension ({@code opus_extension_iterator_reset}).
         */
        public void reset() {
            repeat = curr = start;
            lastLong = -1;
            currLen = len;
            repeatFrame = currFrame = 0;
            trailingShortLen = 0;
        }

        /**
         * Stops the iteration at the extensions of a frame ({@code opus_extension_iterator_set_frame_max}).
         *
         * @param frameMax the first frame whose extensions are not returned
         */
        public void setFrameMax(int frameMax) {
            this.frameMax = frameMax;
        }

        /**
         * Skips the payload of an extension whose header byte is {@code idByte} ({@code skip_extension_payload}),
         * leaving its end in {@link #pos} and the size of its length code in {@link #headerSize}; a repeat
         * indicator has no payload of its own.
         *
         * @return the number of bytes left after the payload, or {@code -1} if it is truncated
         */
        private int skipPayload(int at, int left, int idByte, int trailingShort) {
            var header = 0;
            var id = idByte >> 1;
            var L = idByte & 1;
            if ((id == 0 && L == 1) || id == 2) {
                // Nothing to do.
            } else if (id > 0 && id < 32) {
                if (left < L) {
                    return -1;
                }
                at += L;
                left -= L;
            } else if (L == 0) {
                if (left < trailingShort) {
                    return -1;
                }
                at += left - trailingShort;
                left = trailingShort;
            } else {
                var bytes = 0;
                int lacing;
                do {
                    if (left < 1) {
                        return -1;
                    }
                    lacing = data[at++] & 0xFF;
                    bytes += lacing;
                    header++;
                    left -= lacing + 1;
                } while (lacing == 255);
                if (left < 0) {
                    return -1;
                }
                at += bytes;
            }
            pos = at;
            headerSize = header;
            return left;
        }

        /**
         * Skips one extension, header byte included ({@code skip_extension}), leaving its end in {@link #pos} and
         * its header size in {@link #headerSize}; a repeat indicator only passes its header byte.
         *
         * @return the number of bytes left after the extension, or {@code -1} if it is truncated
         */
        private int skip(int at, int left) {
            if (left == 0) {
                pos = at;
                headerSize = 0;
                return 0;
            }
            if (left < 1) {
                return -1;
            }
            var idByte = data[at] & 0xFF;
            left = skipPayload(at + 1, left - 1, idByte, 0);
            if (left >= 0) {
                headerSize++;
            }
            return left;
        }

        /**
         * Returns the next repeated extension ({@code opus_extension_iterator_next_repeat}).
         *
         * @return 1 if one was found, 0 when the repeats are over, or {@code OPUS_INVALID_PACKET}
         */
        private int nextRepeat(Extension ext) {
            for (; repeatFrame < nbFrames; repeatFrame++) {
                while (srcLen > 0) {
                    var repeatIdByte = data[src] & 0xFF;
                    // This extension was skipped before, so the skip succeeds.
                    srcLen = skip(src, srcLen);
                    src = pos;
                    // Padding and separators with a 0 increment are not repeated.
                    if (repeatIdByte <= 3) {
                        continue;
                    }
                    // With L == 0 on the repeat indicator, the last repeated long extension takes the rest.
                    if (repeatL == 0 && repeatFrame + 1 >= nbFrames && src == lastLong) {
                        repeatIdByte &= ~1;
                    }
                    var curr0 = curr;
                    currLen = skipPayload(curr, currLen, repeatIdByte, trailingShortLen);
                    if (currLen < 0) {
                        return OPUS_INVALID_PACKET;
                    }
                    curr = pos;
                    if (repeatFrame >= frameMax) {
                        continue;
                    }
                    if (ext != null) {
                        ext.id = repeatIdByte >> 1;
                        ext.frame = repeatFrame;
                        ext.offset = curr0 + headerSize;
                        ext.length = curr - curr0 - headerSize;
                    }
                    return 1;
                }
                // The extensions of this frame are repeated.
                src = repeat;
                srcLen = repeatLen;
            }
            repeat = curr;
            lastLong = -1;
            // With L == 0 the data an L == 0 long extension did not consume moves on to the next frame.
            if (repeatL == 0) {
                currFrame++;
                if (currFrame >= nbFrames) {
                    currLen = 0;
                }
            }
            repeatFrame = 0;
            return 0;
        }

        /**
         * Returns the next extension, excluding padding, separators and repeat indicators but including the
         * repeated extensions ({@code opus_extension_iterator_next}).
         *
         * @param ext receives the extension, or {@code null} to only advance
         * @return 1 if one was found, 0 at the end, or {@code OPUS_INVALID_PACKET} if the area is malformed
         */
        public int next(Extension ext) {
            if (currLen < 0) {
                return OPUS_INVALID_PACKET;
            }
            if (repeatFrame > 0) {
                var ret = nextRepeat(ext);
                if (ret != 0) {
                    return ret;
                }
            }
            if (currFrame >= frameMax) {
                return 0;
            }
            while (currLen > 0) {
                var curr0 = curr;
                var id = (data[curr0] & 0xFF) >> 1;
                var L = data[curr0] & 1;
                currLen = skip(curr, currLen);
                if (currLen < 0) {
                    return OPUS_INVALID_PACKET;
                }
                curr = pos;
                if (id == 1) {
                    if (L == 0) {
                        currFrame++;
                    } else {
                        var increment = data[curr0 + 1] & 0xFF;
                        if (increment == 0) {
                            continue;
                        }
                        currFrame += increment;
                    }
                    if (currFrame >= nbFrames) {
                        currLen = -1;
                        return OPUS_INVALID_PACKET;
                    }
                    if (currFrame >= frameMax) {
                        currLen = 0;
                    }
                    repeat = curr;
                    lastLong = -1;
                    trailingShortLen = 0;
                } else if (id == 2) {
                    repeatL = L;
                    repeatFrame = currFrame + 1;
                    repeatLen = curr0 - repeat;
                    src = repeat;
                    srcLen = repeatLen;
                    var ret = nextRepeat(ext);
                    if (ret != 0) {
                        return ret;
                    }
                } else if (id > 2) {
                    // The end of the last long extension, whose L flag a repeat with L == 0 clears; the payload
                    // bytes of the short extensions after it.
                    if (id >= 32) {
                        lastLong = curr;
                        trailingShortLen = 0;
                    } else {
                        trailingShortLen += L;
                    }
                    if (ext != null) {
                        ext.id = id;
                        ext.frame = currFrame;
                        ext.offset = curr0 + headerSize;
                        ext.length = curr - curr0 - headerSize;
                    }
                    return 1;
                }
            }
            return 0;
        }

        /**
         * Returns the next extension of an id ({@code opus_extension_iterator_find}).
         *
         * @param ext receives the extension; left unchanged when none is found
         * @param id the extension id to look for, 3 to 127
         * @return 1 if one was found, 0 at the end, or {@code OPUS_INVALID_PACKET} if the area is malformed
         */
        public int find(Extension ext, int id) {
            var curr = current;
            for (;;) {
                var ret = next(curr);
                if (ret <= 0) {
                    return ret;
                }
                if (curr.id == id) {
                    ext.id = curr.id;
                    ext.frame = curr.frame;
                    ext.offset = curr.offset;
                    ext.length = curr.length;
                    return ret;
                }
            }
        }

        /**
         * Copies the position of another iterator into this one (a struct copy of {@code OpusExtensionIterator}).
         *
         * @param o the iterator to copy
         */
        public void copyFrom(Iterator o) {
            data = o.data;
            start = o.start;
            len = o.len;
            curr = o.curr;
            currLen = o.currLen;
            repeat = o.repeat;
            lastLong = o.lastLong;
            src = o.src;
            srcLen = o.srcLen;
            repeatLen = o.repeatLen;
            trailingShortLen = o.trailingShortLen;
            nbFrames = o.nbFrames;
            frameMax = o.frameMax;
            repeatFrame = o.repeatFrame;
            currFrame = o.currFrame;
            repeatL = o.repeatL;
            pos = o.pos;
            headerSize = o.headerSize;
        }
    }

    /**
     * Counts the extensions of a padding area, excluding padding, separators and repeat indicators but including the
     * repeated extensions ({@code opus_packet_extensions_count}); a malformed area counts the extensions before the
     * error.
     *
     * @param data the buffer
     * @param offset the index of the padding area
     * @param len its length
     * @param nbFrames the number of frames of the packet
     * @return the count
     */
    public static int count(byte[] data, int offset, int len, int nbFrames) {
        return count(new Iterator(), data, offset, len, nbFrames);
    }

    /**
     * Counts the extensions of a padding area as {@link #count(byte[], int, int, int)} does, with an iterator the
     * caller keeps, so that a caller on a per-packet path allocates nothing.
     *
     * @param iterator the iterator, reinitialized
     * @param data the buffer
     * @param offset the index of the padding area
     * @param len its length
     * @param nbFrames the number of frames of the packet
     * @return the count
     */
    public static int count(Iterator iterator, byte[] data, int offset, int len, int nbFrames) {
        iterator.init(data, offset, len, nbFrames);
        var count = 0;
        while (iterator.next(null) > 0) {
            count++;
        }
        return count;
    }

    /**
     * Lists the extensions of a padding area in bitstream order, excluding padding, separators and repeat indicators
     * but including the repeated extensions ({@code opus_packet_extensions_parse}).
     *
     * @param data the buffer
     * @param offset the index of the padding area
     * @param len its length
     * @param nbFrames the number of frames of the packet
     * @param ids receives the extension ids
     * @param frames receives the frame of each extension
     * @param offsets receives the payload index of each extension
     * @param lengths receives the payload length of each extension
     * @param first the index of the first array entry to fill
     * @param capacity the number of entries available from {@code first}
     * @return the number of extensions listed, {@code OPUS_INVALID_PACKET} if the area is malformed or
     * {@code OPUS_BUFFER_TOO_SMALL} if the arrays are too short
     */
    public static int parse(byte[] data, int offset, int len, int nbFrames, int[] ids, int[] frames, int[] offsets,
                            int[] lengths, int first, int capacity) {
        return parse(new Iterator(), new Extension(), data, offset, len, nbFrames, ids, frames, offsets, lengths, first,
                capacity);
    }

    /**
     * Lists the extensions of a padding area as {@link #parse(byte[], int, int, int, int[], int[], int[], int[], int,
     * int)} does, with an iterator and an extension the caller keeps, so that a caller on a per-packet path allocates
     * nothing.
     *
     * @param iterator the iterator, reinitialized
     * @param ext receives each extension in turn
     * @param data the buffer
     * @param offset the index of the padding area
     * @param len its length
     * @param nbFrames the number of frames of the packet
     * @param ids receives the extension ids
     * @param frames receives the frame of each extension
     * @param offsets receives the payload index of each extension
     * @param lengths receives the payload length of each extension
     * @param first the index of the first array entry to fill
     * @param capacity the number of entries available from {@code first}
     * @return the number of extensions listed, {@code OPUS_INVALID_PACKET} if the area is malformed or
     * {@code OPUS_BUFFER_TOO_SMALL} if the arrays are too short
     */
    public static int parse(Iterator iterator, Extension ext, byte[] data, int offset, int len, int nbFrames,
                            int[] ids, int[] frames, int[] offsets, int[] lengths, int first, int capacity) {
        iterator.init(data, offset, len, nbFrames);
        var count = 0;
        for (;; count++) {
            var ret = iterator.next(ext);
            if (ret < 0) {
                return ret;
            }
            if (ret == 0) {
                return count;
            }
            if (count == capacity) {
                return OPUS_BUFFER_TOO_SMALL;
            }
            ids[first + count] = ext.id;
            frames[first + count] = ext.frame;
            offsets[first + count] = ext.offset;
            lengths[first + count] = ext.length;
        }
    }

    /**
     * Writes the payload of an extension, without its header byte ({@code write_extension_payload}).
     *
     * @return the position after it, or {@code OPUS_BAD_ARG} or {@code OPUS_BUFFER_TOO_SMALL}
     */
    private static int writePayload(byte[] out, int outOffset, int len, int pos, byte[] buffer, int id, int offset,
                                    int length, boolean last) {
        if (id < 32) {
            if (length < 0 || length > 1) {
                return OPUS_BAD_ARG;
            }
            if (length > 0) {
                if (len - pos < length) {
                    return OPUS_BUFFER_TOO_SMALL;
                }
                if (out != null) {
                    out[outOffset + pos] = buffer[offset];
                }
                pos++;
            }
        } else {
            if (length < 0) {
                return OPUS_BAD_ARG;
            }
            var lengthBytes = last ? 0 : 1 + length / 255;
            if (len - pos < lengthBytes + length) {
                return OPUS_BUFFER_TOO_SMALL;
            }
            if (!last) {
                for (var j = 0; j < length / 255; j++) {
                    if (out != null) {
                        out[outOffset + pos] = (byte) 255;
                    }
                    pos++;
                }
                if (out != null) {
                    out[outOffset + pos] = (byte) (length % 255);
                }
                pos++;
            }
            if (out != null) {
                System.arraycopy(buffer, offset, out, outOffset + pos, length);
            }
            pos += length;
        }
        return pos;
    }

    /**
     * Writes an extension, header byte included ({@code write_extension}).
     *
     * @return the position after it, or {@code OPUS_BAD_ARG} or {@code OPUS_BUFFER_TOO_SMALL}
     */
    private static int write(byte[] out, int outOffset, int len, int pos, byte[] buffer, int id, int offset,
                             int length, boolean last) {
        if (len - pos < 1) {
            return OPUS_BUFFER_TOO_SMALL;
        }
        if (out != null) {
            out[outOffset + pos] = (byte) ((id << 1) + (id < 32 ? length : last ? 0 : 1));
        }
        return writePayload(out, outOffset, len, pos + 1, buffer, id, offset, length, last);
    }

    /**
     * Writes extensions in frame order, inserting separators and repeating the extensions of a frame that every later
     * frame also carries, with the same ids (and lengths, for ids below 32) in the same order, and optionally fills the
     * rest of {@code len} with leading padding bytes ({@code opus_packet_extensions_generate}).
     *
     * @param out the buffer to write, or {@code null} to only measure
     * @param outOffset the index of the first byte to write
     * @param len the space available
     * @param buffers the buffer holding the payload of each extension
     * @param ids the extension ids, from 3 to 127
     * @param frames the frame of each extension, below {@code nbFrames}
     * @param offsets the payload index of each extension in its buffer
     * @param lengths the payload length of each extension; 0 or 1 for ids below 32
     * @param count the number of extensions
     * @param nbFrames the number of frames of the packet, at most 48
     * @param pad whether to fill the whole of {@code len}
     * @return the number of bytes written, or {@code OPUS_BAD_ARG} or {@code OPUS_BUFFER_TOO_SMALL}
     */
    public static int generate(byte[] out, int outOffset, int len, byte[][] buffers, int[] ids, int[] frames,
                               int[] offsets, int[] lengths, int count, int nbFrames, boolean pad) {
        if (nbFrames > OpusPacket.MAX_FRAMES) {
            return OPUS_BAD_ARG;
        }
        return generate(out, outOffset, len, buffers, ids, frames, offsets, lengths, count, nbFrames, pad,
                new int[nbFrames], new int[nbFrames], new int[nbFrames]);
    }

    /**
     * Writes the extensions as {@link #generate(byte[], int, int, byte[][], int[], int[], int[], int[], int, int,
     * boolean)} does, with three scratch arrays of at least {@code nbFrames} entries the caller keeps, so that a
     * caller on a per-packet path allocates nothing.
     *
     * @param out the buffer to write, or {@code null} to only measure
     * @param outOffset the index of the first byte to write
     * @param len the space available
     * @param buffers the buffer holding the payload of each extension
     * @param ids the extension ids, from 3 to 127
     * @param frames the frame of each extension, below {@code nbFrames}
     * @param offsets the payload index of each extension in its buffer
     * @param lengths the payload length of each extension; 0 or 1 for ids below 32
     * @param count the number of extensions
     * @param nbFrames the number of frames of the packet, at most 48
     * @param pad whether to fill the whole of {@code len}
     * @param frameMinIdx scratch: the first extension of each frame
     * @param frameMaxIdx scratch: the end of the extensions of each frame
     * @param frameRepeatIdx scratch: the next extension of each frame a repeat indicator covers
     * @return the number of bytes written, or {@code OPUS_BAD_ARG} or {@code OPUS_BUFFER_TOO_SMALL}
     */
    public static int generate(byte[] out, int outOffset, int len, byte[][] buffers, int[] ids, int[] frames,
                               int[] offsets, int[] lengths, int count, int nbFrames, boolean pad, int[] frameMinIdx,
                               int[] frameMaxIdx, int[] frameRepeatIdx) {
        if (nbFrames > OpusPacket.MAX_FRAMES) {
            return OPUS_BAD_ARG;
        }
        // Bounds of each frame's extensions, so that the work is linear when they come in frame order.
        java.util.Arrays.fill(frameMinIdx, 0, nbFrames, count);
        java.util.Arrays.fill(frameMaxIdx, 0, nbFrames, 0);
        for (var i = 0; i < count; i++) {
            var f = frames[i];
            if (f < 0 || f >= nbFrames) {
                return OPUS_BAD_ARG;
            }
            if (ids[i] < 3 || ids[i] > 127) {
                return OPUS_BAD_ARG;
            }
            frameMinIdx[f] = Math.min(frameMinIdx[f], i);
            frameMaxIdx[f] = Math.max(frameMaxIdx[f], i + 1);
        }
        System.arraycopy(frameMinIdx, 0, frameRepeatIdx, 0, nbFrames);
        var currFrame = 0;
        var pos = 0;
        var written = 0;
        for (var f = 0; f < nbFrames; f++) {
            var lastLongIdx = -1;
            var repeatCount = 0;
            if (f + 1 < nbFrames) {
                for (var i = frameMinIdx[f]; i < frameMaxIdx[f]; i++) {
                    if (frames[i] != f) {
                        continue;
                    }
                    // Whether every later frame carries this extension next.
                    int g;
                    for (g = f + 1; g < nbFrames; g++) {
                        if (frameRepeatIdx[g] >= frameMaxIdx[g]) {
                            break;
                        }
                        var r = frameRepeatIdx[g];
                        if (ids[r] != ids[i]) {
                            break;
                        }
                        if (ids[r] < 32 && lengths[r] != lengths[i]) {
                            break;
                        }
                    }
                    if (g < nbFrames) {
                        break;
                    }
                    // The last instance of a repeated long extension, whose L flag may change.
                    if (ids[i] >= 32) {
                        lastLongIdx = frameRepeatIdx[nbFrames - 1];
                    }
                    for (g = f + 1; g < nbFrames; g++) {
                        var j = frameRepeatIdx[g] + 1;
                        while (j < frameMaxIdx[g] && frames[j] != g) {
                            j++;
                        }
                        frameRepeatIdx[g] = j;
                    }
                    repeatCount++;
                    // The repeat indicator follows this extension.
                    frameRepeatIdx[f] = i;
                }
            }
            for (var i = frameMinIdx[f]; i < frameMaxIdx[f]; i++) {
                if (frames[i] != f) {
                    continue;
                }
                if (f != currFrame) {
                    var diff = f - currFrame;
                    if (len - pos < 2) {
                        return OPUS_BUFFER_TOO_SMALL;
                    }
                    if (diff == 1) {
                        if (out != null) {
                            out[outOffset + pos] = 0x02;
                        }
                        pos++;
                    } else {
                        if (out != null) {
                            out[outOffset + pos] = 0x03;
                            out[outOffset + pos + 1] = (byte) diff;
                        }
                        pos += 2;
                    }
                    currFrame = f;
                }
                pos = write(out, outOffset, len, pos, buffers[i], ids[i], offsets[i], lengths[i],
                        written == count - 1);
                if (pos < 0) {
                    return pos;
                }
                written++;
                if (repeatCount > 0 && frameRepeatIdx[f] == i) {
                    var nbRepeated = repeatCount * (nbFrames - (f + 1));
                    var last = written + nbRepeated == count || (lastLongIdx < 0 && i + 1 >= frameMaxIdx[f]);
                    if (len - pos < 1) {
                        return OPUS_BUFFER_TOO_SMALL;
                    }
                    if (out != null) {
                        out[outOffset + pos] = (byte) (last ? 0x04 : 0x05);
                    }
                    pos++;
                    for (var g = f + 1; g < nbFrames; g++) {
                        var j = frameMinIdx[g];
                        for (; j < frameRepeatIdx[g]; j++) {
                            if (frames[j] == g) {
                                pos = writePayload(out, outOffset, len, pos, buffers[j], ids[j], offsets[j],
                                        lengths[j], last && j == lastLongIdx);
                                if (pos < 0) {
                                    return pos;
                                }
                                written++;
                            }
                        }
                        frameMinIdx[g] = j;
                    }
                    if (last) {
                        currFrame++;
                    }
                }
            }
        }
        if (pad && pos < len) {
            var padding = len - pos;
            if (out != null) {
                System.arraycopy(out, outOffset, out, outOffset + padding, pos);
                for (var i = 0; i < padding; i++) {
                    out[outOffset + i] = 0x01;
                }
            }
            pos += padding;
        }
        return pos;
    }
}

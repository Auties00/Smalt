package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.internal.SegmentSource;
import com.github.auties00.smalt.container.ts.SampleAesKey;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.cenc.CencCipher;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.header.Crc16;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Presents the packed audio segments of an HLS media playlist (RFC 8216 clause 3.4) as one elementary stream: each
 * segment without the ID3 tag that opens it, and the frames of a segment encrypted with {@code SAMPLE-AES}
 * decrypted as Apple's "MPEG-2 Stream Encryption Format for HTTP Live Streaming" defines for packed audio.
 *
 * <p>In an encrypted segment every ADTS frame keeps its header and the 16 bytes after it clear and has the whole
 * 16-byte blocks after them encrypted with AES-128 in CBC mode, the chain started from the segment's initialization
 * vector at each frame; every AC-3 syncframe, and every syncframe of an E-AC-3 frame (an independent syncframe of
 * substream zero with the syncframes of the substreams after it), keeps its first 16 bytes clear and has the whole
 * blocks after them encrypted, one chain per frame. The bytes after the last whole block of a frame or syncframe are
 * clear. The {@code com.apple.streaming.audioDescription} frame of the ID3 tag, the audio setup information, names
 * the codec; the frames are described from their own headers, which stay clear. The first AC-3 or E-AC-3
 * syncframe a key decrypts must pass its CRC check, so that a wrong key or initialization vector fails instead of
 * giving noise.
 *
 * <p>The source checks what it can report as content when it is built: the ID3 tag of every segment, the codec of
 * every encrypted segment, the allocation of each encrypted segment within the limits and the CRC check of the
 * first syncframe of each key. A clear segment is read through; an encrypted one is read and decrypted whole when
 * it is first read, and kept until another encrypted segment is read. Instances are not thread-safe.
 */
final class PackedAudioSource implements MediaSource {
    /**
     * The owner of the ID3 {@code PRIV} frame that times a packed audio segment.
     */
    private static final String TIMESTAMP_OWNER = "com.apple.streaming.transportStreamTimestamp";

    /**
     * The owner of the ID3 {@code PRIV} frame holding the audio setup information of an encrypted segment.
     */
    private static final String SETUP_OWNER = "com.apple.streaming.audioDescription";

    /**
     * The most bytes of a segment's ID3 tag searched for its frames.
     */
    private static final int MAX_TAG = 1 << 16;

    /**
     * The clear bytes at the start of a frame, after an ADTS header.
     */
    private static final int LEADER = 16;

    /**
     * The codecs of encrypted packed audio, by how their frames are found.
     */
    private enum Framing {
        /**
         * AAC in ADTS frames: the audio types {@code zaac}, {@code zach} and {@code zacp}.
         */
        ADTS,

        /**
         * AC-3 syncframes: the audio type {@code zac3}.
         */
        AC3,

        /**
         * E-AC-3 frames: the audio type {@code zec3}.
         */
        EAC3
    }

    /**
     * The segments joined, decrypted when encrypted whole with {@code AES-128}.
     */
    private final SegmentSource joined;

    /**
     * The offset in {@link #joined} of each segment's first byte after its ID3 tag.
     */
    private final long[] payloads;

    /**
     * The offset in this source of each segment's first byte, and the size of this source last.
     */
    private final long[] starts;

    /**
     * The {@code SAMPLE-AES} key of each segment, {@code null} for a clear one.
     */
    private final SampleAesKey[] keys;

    /**
     * The location of each segment, for messages.
     */
    private final String[] uris;

    /**
     * How the frames of each segment encrypted with {@code SAMPLE-AES} are found, {@code null} for a clear one.
     */
    private final Framing[] framings;

    /**
     * The MPEG-2 timestamp of the first segment's first frame, or {@code null}.
     */
    private final Long origin;

    /**
     * The audio setup information of the first segment, or {@code null} when it has none.
     */
    private final Setup setup;

    /**
     * The index of the segment held in {@link #decrypted}, or -1.
     */
    private int decryptedSegment = -1;

    /**
     * The payload of {@link #decryptedSegment}, decrypted.
     */
    private byte[] decrypted;

    /**
     * The key of {@link #cipher}, or {@code null}.
     */
    private SampleAesKey current;

    /**
     * The cipher of {@link #current}, or {@code null}.
     */
    private CencCipher cipher;

    /**
     * Presents packed audio segments.
     *
     * @param joined the segments joined, decrypted when encrypted whole; closed by {@link #close()}
     * @param uris the location of each segment
     * @param keys the {@code SAMPLE-AES} key of each segment, {@code null} for a clear one, or {@code null} when no
     * segment is encrypted with {@code SAMPLE-AES}
     * @param limits the limits of a segment read whole
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if an ID3 tag is truncated, the audio setup information of an encrypted segment
     * names a codec other than its frames', or the first syncframe a key decrypts fails its CRC check
     * @throws MediaException.Unsupported.Feature if an encrypted segment is MP3 or another codec {@code SAMPLE-AES}
     * does not define
     * @throws MediaException.LimitExceeded if an encrypted segment, which is read whole, exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    PackedAudioSource(SegmentSource joined, List<String> uris, List<SampleAesKey> keys, MediaLimits limits)
            throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, InterruptedException {
        this.joined = Objects.requireNonNull(joined, "joined");
        Objects.requireNonNull(limits, "limits");
        var count = uris.size();
        this.uris = uris.toArray(String[]::new);
        this.keys = keys == null ? new SampleAesKey[count] : keys.toArray(SampleAesKey[]::new);
        if (this.keys.length != count) {
            throw new IllegalArgumentException(this.keys.length + " keys for " + count + " segments");
        }
        this.payloads = new long[count];
        this.starts = new long[count + 1];
        Long first = null;
        for (var index = 0; index < count; index++) {
            var start = joined.start(index);
            var end = index + 1 < count ? joined.start(index + 1) : joined.size();
            var tag = tagSize(start, end);
            if (index == 0) {
                first = tag > 0 ? timestamp(start, tag) : null;
            }
            payloads[index] = start + tag;
            starts[index + 1] = starts[index] + (end - start - tag);
        }
        this.origin = first;
        this.setup = count > 0 && this.keys[0] != null ? setupOf(0) : null;
        this.framings = new Framing[count];
        var verified = new HashSet<SampleAesKey>();
        for (var index = 0; index < count; index++) {
            var key = this.keys[index];
            if (key == null) {
                continue;
            }
            var size = starts[index + 1] - starts[index];
            LimitChecks.checkAllocationLimits(limits, size);
            var head = new byte[(int) Math.min(6, size)];
            joined.readFully(payloads[index], head, 0, head.length);
            var framing = framing(index, head);
            framings[index] = framing;
            if (framing != Framing.ADTS && !verified.contains(key) && verify(index, key)) {
                verified.add(key);
            }
        }
    }

    /**
     * {@return the 90 kHz MPEG-2 timestamp of the first frame of the first segment, from the
     * {@code com.apple.streaming.transportStreamTimestamp} frame of its ID3 tag, or {@code null} when it has none}
     */
    Long origin() {
        return origin;
    }

    /**
     * The audio setup information of an encrypted segment ("MPEG-2 Stream Encryption Format for HTTP Live
     * Streaming", Audio Setup Information).
     *
     * @param audioType the audio type, such as {@code zach}
     * @param priming the samples of encoder delay at the start of the stream, in samples of the AAC core rate
     * @param data the setup data: the {@code AudioSpecificConfig}, or the {@code dac3} or {@code dec3} payload
     */
    record Setup(String audioType, int priming, byte[] data) {
    }

    /**
     * {@return the audio setup information of the first segment, or {@code null} when it is clear or has none or
     * a truncated one}
     */
    Setup setup() {
        return setup;
    }

    /**
     * Reads the audio setup information of a segment.
     *
     * @param index the index of the segment
     * @return the setup information, or {@code null} when its tag has none or a truncated one
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    private Setup setupOf(int index) throws IOException, InterruptedException {
        var start = joined.start(index);
        var tag = payloads[index] - start;
        var frames = tag > 0 ? tag(start, tag) : null;
        var data = frames == null ? null : frames.privateFrame(SETUP_OWNER);
        if (data == null || data.length < 8 || data.length < 8 + (data[7] & 0xFF)) {
            return null;
        }
        return new Setup(new String(data, 0, 4, StandardCharsets.ISO_8859_1), (data[4] & 0xFF) << 8 | data[5] & 0xFF,
                Arrays.copyOfRange(data, 8, 8 + (data[7] & 0xFF)));
    }

    @Override
    public long size() {
        return starts[starts.length - 1];
    }

    @Override
    public int read(long position, byte[] buffer, int offset, int length) throws IOException, InterruptedException {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (position < 0) {
            throw new IndexOutOfBoundsException("position " + position);
        }
        if (length == 0) {
            return 0;
        }
        if (position >= size()) {
            return -1;
        }
        var index = Arrays.binarySearch(starts, position);
        if (index < 0) {
            index = -index - 2;
        }
        while (starts[index + 1] == starts[index]) {
            index++;
        }
        var within = position - starts[index];
        var take = (int) Math.min(length, starts[index + 1] - position);
        if (keys[index] == null) {
            return joined.read(payloads[index] + within, buffer, offset, take);
        }
        System.arraycopy(decrypt(index), (int) within, buffer, offset, take);
        return take;
    }

    @Override
    public void close() {
        joined.close();
    }

    /**
     * Returns the size of the ID3 tag that opens a segment.
     *
     * @param start the offset of the segment in {@link #joined}
     * @param end the offset past its end
     * @return the size of the tag, its header and footer included, or zero when the segment opens with none
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the tag runs past the segment
     * @throws InterruptedException if the thread is interrupted
     */
    private long tagSize(long start, long end) throws IOException, MediaException.Malformed, InterruptedException {
        if (end - start < 10) {
            return 0;
        }
        var header = new byte[10];
        joined.readFully(start, header, 0, 10);
        if (header[0] != 'I' || header[1] != 'D' || header[2] != '3') {
            return 0;
        }
        var size = 10L + synchsafe(header, 6) + ((header[5] & 0x10) != 0 ? 10 : 0);
        if (size > end - start) {
            throw new MediaException.Malformed("the ID3 tag of a packed audio segment runs past its end");
        }
        return size;
    }

    /**
     * The frames of an ID3v2.3 or ID3v2.4 tag.
     *
     * @param body the bytes after the tag header, up to {@value #MAX_TAG}
     * @param synchsafe whether frame sizes are synchsafe integers, as in ID3v2.4
     */
    private record Tag(byte[] body, boolean synchsafe) {
        /**
         * {@return the data of the {@code PRIV} frame of an owner, or {@code null}}
         *
         * @param owner the owner identifier
         */
        byte[] privateFrame(String owner) {
            return PackedAudioSource.privateFrame(body, synchsafe, owner);
        }
    }

    /**
     * Reads the frames of a segment's ID3 tag, up to {@value #MAX_TAG} bytes.
     *
     * @param start the offset of the segment in {@link #joined}
     * @param tag the size of the tag
     * @return the frames, or {@code null} for a version other than 3 and 4
     */
    private Tag tag(long start, long tag) throws IOException, InterruptedException {
        var header = new byte[10];
        joined.readFully(start, header, 0, 10);
        if (header[3] < 3 || header[3] > 4) {
            return null;
        }
        var body = new byte[(int) Math.min(MAX_TAG, Math.min(tag - 10, synchsafe(header, 6)))];
        joined.readFully(start + 10, body, 0, body.length);
        return new Tag(body, header[3] == 4);
    }

    /**
     * Reads the timestamp of a segment (RFC 8216 clause 3.4): the 33-bit MPEG-2 timestamp of its first frame, in
     * the {@code PRIV} frame of {@value #TIMESTAMP_OWNER}.
     *
     * @param start the offset of the segment in {@link #joined}
     * @param tag the size of its ID3 tag
     * @return the 90 kHz timestamp, or {@code null} when the tag has no such frame
     */
    private Long timestamp(long start, long tag) throws IOException, InterruptedException {
        var frames = tag(start, tag);
        var data = frames == null ? null : frames.privateFrame(TIMESTAMP_OWNER);
        if (data == null || data.length != 8) {
            return null;
        }
        var value = 0L;
        for (var octet : data) {
            value = value << 8 | octet & 0xFF;
        }
        return value & ((1L << 33) - 1);
    }

    /**
     * Returns the data of the {@code PRIV} frame of an owner in the body of an ID3v2.3 or ID3v2.4 tag.
     *
     * @param tag the body of the tag
     * @param synchsafe whether frame sizes are synchsafe integers, as in ID3v2.4
     * @param owner the owner identifier
     * @return the data after the owner, or {@code null} when no frame of the owner is found
     */
    private static byte[] privateFrame(byte[] tag, boolean synchsafe, String owner) {
        var name = owner.getBytes(StandardCharsets.ISO_8859_1);
        for (var at = 0; at + 10 <= tag.length; ) {
            if (tag[at] == 0) {
                return null;
            }
            var length = synchsafe ? synchsafe(tag, at + 4)
                    : (tag[at + 4] & 0xFF) << 24 | (tag[at + 5] & 0xFF) << 16 | (tag[at + 6] & 0xFF) << 8
                    | tag[at + 7] & 0xFF;
            var body = at + 10;
            if (length < 0 || body + (long) length > tag.length) {
                return null;
            }
            if (tag[at] == 'P' && tag[at + 1] == 'R' && tag[at + 2] == 'I' && tag[at + 3] == 'V'
                    && length > name.length && Arrays.equals(tag, body, body + name.length, name, 0, name.length)
                    && tag[body + name.length] == 0) {
                return Arrays.copyOfRange(tag, body + name.length + 1, body + length);
            }
            at = body + length;
        }
        return null;
    }

    /**
     * Reads a 28-bit synchsafe integer.
     *
     * @param data the bytes
     * @param offset the index of its first byte
     * @return the value
     */
    private static int synchsafe(byte[] data, int offset) {
        return (data[offset] & 0x7F) << 21 | (data[offset + 1] & 0x7F) << 14 | (data[offset + 2] & 0x7F) << 7
                | data[offset + 3] & 0x7F;
    }

    /**
     * Returns the payload of an encrypted segment, decrypted.
     *
     * @param index the index of the segment
     * @return the payload
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    private byte[] decrypt(int index) throws IOException, InterruptedException {
        if (decryptedSegment == index) {
            return decrypted;
        }
        // the constructor checked the allocation of the segment within the limits
        var data = new byte[(int) (starts[index + 1] - starts[index])];
        joined.readFully(payloads[index], data, 0, data.length);
        var key = keys[index];
        if (!key.equals(current)) {
            cipher = new CencCipher(key.key());
            current = key;
        }
        var iv = key.initializationVector();
        switch (framings[index]) {
            case ADTS -> adts(data, iv);
            case AC3, EAC3 -> ac3(data, iv);
        }
        decrypted = data;
        decryptedSegment = index;
        return data;
    }

    /**
     * Checks the CRC of the first syncframe of an AC-3 or E-AC-3 segment that a key decrypts in full, as
     * {@link #ac3(byte[], byte[])} decrypts it; a damaged syncframe ends the search, as it ends the decryption.
     *
     * @param index the index of the segment
     * @param key the key of the segment
     * @return whether a syncframe was checked, {@code false} when the segment has none of at least 32 bytes before
     * its end or a damaged syncframe
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the syncframe fails its CRC check
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean verify(int index, SampleAesKey key) throws IOException, MediaException.Malformed,
            InterruptedException {
        var check = new CencCipher(key.key());
        var iv = key.initializationVector();
        var start = payloads[index];
        var end = start + starts[index + 1] - starts[index];
        var header = new byte[6];
        for (var position = start; end - position >= 6; ) {
            joined.readFully(position, header, 0, 6);
            var size = Ac3Configs.frameLength(header, 0, 6);
            if (size <= 0 || size > end - position) {
                return false;
            }
            if (Ac3Configs.startsAccessUnit(header, 0)) {
                check.restartChain(iv);
            }
            if (size > LEADER) {
                var frame = new byte[size];
                joined.readFully(position, frame, 0, size);
                check.cbcChained(false, frame, LEADER, size - LEADER);
                if (size >= 2 * LEADER) {
                    // crc2 makes the CRC-16 of a whole syncframe after its sync word zero (ATSC A/52 clause 5.4.1.1
                    // and Annex E)
                    if (Crc16.crc16(0, frame, 2, size - 2) != 0) {
                        throw new MediaException.Malformed("the packed audio segment " + uris[index] + " does not "
                                + "decrypt to valid syncframes: the SAMPLE-AES key or initialization vector is wrong");
                    }
                    return true;
                }
            }
            position += size;
        }
        return false;
    }

    /**
     * Returns how the frames of an encrypted segment are found: from the audio type of its audio setup information,
     * which must agree with the sync word of its first frame, or from that sync word when the tag has no setup.
     *
     * @param index the index of the segment
     * @param data the first six bytes of its payload, or the whole payload when it is shorter
     * @return the framing
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the audio setup information is truncated or names a codec other than the
     * frames', or the segment starts with no frame
     * @throws MediaException.Unsupported.Feature if the segment is MP3 or another codec {@code SAMPLE-AES} does not
     * define
     * @throws InterruptedException if the thread is interrupted
     */
    private Framing framing(int index, byte[] data) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, InterruptedException {
        Framing found = null;
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xF6) == 0xF0) {
            found = Framing.ADTS;
        } else if (data.length >= 6 && data[0] == 0x0B && data[1] == 0x77) {
            found = (data[5] & 0xFF) >> 3 <= 10 ? Framing.AC3 : Framing.EAC3;
        } else if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xE0) == 0xE0) {
            throw new MediaException.Unsupported.Feature("hls sample-aes", "the packed audio segment " + uris[index]
                    + " is MPEG audio, which SAMPLE-AES does not define");
        }
        var start = joined.start(index);
        var tag = payloads[index] - start;
        var frames = tag > 0 ? tag(start, tag) : null;
        var setup = frames == null ? null : frames.privateFrame(SETUP_OWNER);
        if (setup == null) {
            if (found == null && data.length > 0) {
                throw new MediaException.Malformed("the packed audio segment " + uris[index]
                        + " starts with no ADTS, AC-3 or E-AC-3 frame");
            }
            return found == null ? Framing.ADTS : found;
        }
        if (setup.length < 4) {
            throw new MediaException.Malformed("the audio setup information of " + uris[index] + " is truncated");
        }
        var type = new String(setup, 0, 4, StandardCharsets.ISO_8859_1);
        var declared = switch (type) {
            case "zaac", "zach", "zacp" -> Framing.ADTS;
            case "zac3" -> Framing.AC3;
            case "zec3" -> Framing.EAC3;
            default -> throw new MediaException.Unsupported.Feature("hls sample-aes", "the packed audio segment "
                    + uris[index] + " declares the audio type " + type + ", which SAMPLE-AES does not define");
        };
        if (found != null && found != declared) {
            throw new MediaException.Malformed("the packed audio segment " + uris[index] + " declares the audio type "
                    + type + " but holds " + found + " frames");
        }
        return declared;
    }

    /**
     * Decrypts the ADTS frames of a payload in place, each from the initialization vector; a damaged frame ends the
     * decryption, leaving what follows for the demuxer to report.
     *
     * @param data the payload
     * @param iv the initialization vector
     */
    private void adts(byte[] data, byte[] iv) {
        for (var position = 0; data.length - position >= 7; ) {
            if ((data[position] & 0xFF) != 0xFF || (data[position + 1] & 0xF6) != 0xF0) {
                return;
            }
            var header = (data[position + 1] & 1) != 0 ? 7 : 9;
            var length = (data[position + 3] & 0x03) << 11 | (data[position + 4] & 0xFF) << 3
                    | (data[position + 5] & 0xFF) >>> 5;
            if (length < header || length > data.length - position) {
                return;
            }
            if (length - header > LEADER) {
                cipher.restartChain(iv);
                cipher.cbcChained(false, data, position + header + LEADER, length - header - LEADER);
            }
            position += length;
        }
    }

    /**
     * Decrypts the AC-3 or E-AC-3 frames of a payload in place, each frame's chain from the initialization vector;
     * a damaged syncframe ends the decryption.
     *
     * @param data the payload
     * @param iv the initialization vector
     */
    private void ac3(byte[] data, byte[] iv) {
        for (var position = 0; data.length - position >= 6; ) {
            var size = Ac3Configs.frameLength(data, position, data.length - position);
            if (size <= 0 || size > data.length - position) {
                return;
            }
            if (Ac3Configs.startsAccessUnit(data, position)) {
                cipher.restartChain(iv);
            }
            if (size > LEADER) {
                cipher.cbcChained(false, data, position + LEADER, size - LEADER);
            }
            position += size;
        }
    }
}

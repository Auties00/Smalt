package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.header.Crc16;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Writes HLS packed audio segments (RFC 8216 clause 3.4) of the committed ADTS, AC-3 and E-AC-3 samples, clear or
 * encrypted with SAMPLE-AES by an encryptor written here from Apple's "MPEG-2 Stream Encryption Format for HTTP Live
 * Streaming", independently of the demuxer's decryption: each ADTS frame's whole blocks after its header and a
 * 16-byte leader, the chain started from the vector at each frame; each AC-3 or E-AC-3 syncframe's whole blocks
 * after its 16-byte leader, one chain per frame (an independent syncframe of substream zero and the syncframes after
 * it). Each segment opens with an ID3v2.4 tag holding a text frame, the timestamp {@code PRIV} frame and, when
 * encrypted, the audio setup information.
 */
public final class PackedAudioStreams {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    private PackedAudioStreams() {
    }

    /**
     * The codecs of packed audio SAMPLE-AES defines.
     */
    public enum Kind {
        AAC("aac", "zaac"),
        AC3("ac3", "zac3"),
        EAC3("ec3", "zec3"),
        /**
         * E-AC-3 with a dependent substream copy after every syncframe, so that frames hold two syncframes.
         */
        EAC3_DEPENDENT("ec3", "zec3");

        /**
         * The extension of the segments.
         */
        public final String extension;

        /**
         * The audio type of the audio setup information.
         */
        public final String audioType;

        Kind(String extension, String audioType) {
            this.extension = extension;
            this.audioType = audioType;
        }
    }

    /**
     * Returns the frames of a sample: ADTS frames, or AC-3 and E-AC-3 frames, each a list of syncframes.
     */
    public static List<List<byte[]>> frames(Kind kind) throws IOException {
        var frames = new ArrayList<List<byte[]>>();
        if (kind == Kind.AAC) {
            var aac = Files.readAllBytes(SAMPLES.resolve("adts").resolve("aac.aac"));
            for (var at = 0; at + 7 <= aac.length; ) {
                var length = (aac[at + 3] & 0x03) << 11 | (aac[at + 4] & 0xFF) << 3 | (aac[at + 5] & 0xFF) >> 5;
                frames.add(List.of(Arrays.copyOfRange(aac, at, at + length)));
                at += length;
            }
            return frames;
        }
        var data = Files.readAllBytes(SAMPLES.resolve("ac3").resolve(kind == Kind.AC3 ? "ac3.ac3" : "eac3.eac3"));
        for (var at = 0; at + 6 <= data.length; ) {
            var length = Ac3Configs.frameLength(data, at, data.length - at);
            if (length <= 0 || at + length > data.length) {
                throw new IllegalStateException("a damaged syncframe at " + at);
            }
            var syncframe = Arrays.copyOfRange(data, at, at + length);
            if (frames.isEmpty() || Ac3Configs.startsAccessUnit(syncframe, 0)) {
                frames.add(new ArrayList<>());
            }
            frames.getLast().add(syncframe);
            if (kind == Kind.EAC3_DEPENDENT) {
                var copy = syncframe.clone();
                copy[2] = (byte) ((copy[2] & 0x3F) | 0x40);
                var crc = Crc16.crc16(0, copy, 2, copy.length - 4);
                copy[copy.length - 2] = (byte) (crc >> 8);
                copy[copy.length - 1] = (byte) crc;
                frames.getLast().add(copy);
            }
            at += length;
        }
        return frames;
    }

    /**
     * Encrypts, in place, the blocks at the given offsets as one AES-128 CBC chain started from the vector.
     */
    private static void cbc(byte[] data, List<Integer> blocks, byte[] key, byte[] iv) {
        if (blocks.isEmpty()) {
            return;
        }
        var joined = new byte[16 * blocks.size()];
        for (var index = 0; index < blocks.size(); index++) {
            System.arraycopy(data, blocks.get(index), joined, 16 * index, 16);
        }
        try {
            var cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            var sealed = cipher.doFinal(joined);
            for (var index = 0; index < blocks.size(); index++) {
                System.arraycopy(sealed, 16 * index, data, blocks.get(index), 16);
            }
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Returns a frame encrypted with SAMPLE-AES: an ADTS frame's whole blocks after its header and a 16-byte
     * leader, or each syncframe's whole blocks after its 16-byte leader, one chain over the frame.
     */
    public static byte[] encrypt(Kind kind, List<byte[]> frame, byte[] key, byte[] iv) {
        var joined = new ByteArrayOutputStream();
        var blocks = new ArrayList<Integer>();
        for (var syncframe : frame) {
            var base = joined.size();
            var leader = kind == Kind.AAC ? ((syncframe[1] & 1) != 0 ? 7 : 9) + 16 : 16;
            for (var at = leader; at + 16 <= syncframe.length; at += 16) {
                blocks.add(base + at);
            }
            joined.writeBytes(syncframe);
        }
        var bytes = joined.toByteArray();
        if (key != null) {
            cbc(bytes, blocks, key, iv);
        }
        return bytes;
    }

    /**
     * Returns an ID3v2.4 frame.
     */
    private static byte[] id3Frame(String id, byte[] body) {
        var frame = new byte[10 + body.length];
        System.arraycopy(id.getBytes(StandardCharsets.ISO_8859_1), 0, frame, 0, 4);
        for (var index = 0; index < 4; index++) {
            frame[4 + index] = (byte) ((body.length >> (7 * (3 - index))) & 0x7F);
        }
        System.arraycopy(body, 0, frame, 10, body.length);
        return frame;
    }

    private static byte[] privateFrame(String owner, byte[] data) {
        var body = new ByteArrayOutputStream();
        body.writeBytes(owner.getBytes(StandardCharsets.ISO_8859_1));
        body.write(0);
        body.writeBytes(data);
        return id3Frame("PRIV", body.toByteArray());
    }

    /**
     * Returns the ID3v2.4 tag of a packed audio segment: a text frame, the timestamp and, for an encrypted segment,
     * the audio setup information of Apple's definition (audio type, priming, version, setup data).
     */
    public static byte[] tag(long timestamp, String audioType, byte[] setup) {
        var frames = new ByteArrayOutputStream();
        frames.writeBytes(id3Frame("TIT2", new byte[]{3, 'a', 'b'}));
        var stamp = new byte[8];
        for (var index = 0; index < 8; index++) {
            stamp[7 - index] = (byte) (timestamp >>> (8 * index));
        }
        frames.writeBytes(privateFrame("com.apple.streaming.transportStreamTimestamp", stamp));
        if (audioType != null) {
            var info = new ByteArrayOutputStream();
            info.writeBytes(audioType.getBytes(StandardCharsets.US_ASCII));
            info.write(0);
            info.write(0);
            info.write(1);
            info.write(setup.length);
            info.writeBytes(setup);
            frames.writeBytes(privateFrame("com.apple.streaming.audioDescription", info.toByteArray()));
        }
        var body = frames.toByteArray();
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{'I', 'D', '3', 4, 0, 0});
        for (var index = 0; index < 4; index++) {
            out.write((body.length >> (7 * (3 - index))) & 0x7F);
        }
        out.writeBytes(body);
        return out.toByteArray();
    }

    /**
     * Returns the setup data of the audio setup information: the AudioSpecificConfig of an ADTS stream, or the
     * header of the first syncframe of an AC-3 or E-AC-3 stream.
     */
    public static byte[] setup(Kind kind, byte[] first) {
        if (kind == Kind.AAC) {
            var frequency = (first[2] >> 2) & 0x0F;
            var channels = (first[2] & 1) << 2 | (first[3] >> 6) & 3;
            return new byte[]{(byte) (((first[2] >> 6 & 3) + 1) << 3 | frequency >> 1),
                    (byte) ((frequency & 1) << 7 | channels << 3)};
        }
        return Arrays.copyOf(first, 10);
    }

    /**
     * Returns a packed audio segment of frames.
     *
     * @param kind the codec
     * @param frames the frames
     * @param timestamp the 90 kHz timestamp of the first frame
     * @param key the SAMPLE-AES key, or {@code null} for a clear segment
     * @param iv the initialization vector, or {@code null}
     * @return the segment
     */
    public static byte[] segment(Kind kind, List<List<byte[]>> frames, long timestamp, byte[] key, byte[] iv) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(tag(timestamp, key != null ? kind.audioType : null, setup(kind, frames.getFirst().getFirst())));
        for (var frame : frames) {
            out.writeBytes(encrypt(kind, frame, key, iv));
        }
        return out.toByteArray();
    }
}

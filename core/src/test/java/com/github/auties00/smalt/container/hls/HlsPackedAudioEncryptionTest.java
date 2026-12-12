package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.EncryptedFixtures;
import com.github.auties00.smalt.container.hls.PackedAudioStreams.Kind;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads HLS packed audio segments (RFC 8216 clause 3.4) encrypted with SAMPLE-AES, as Apple's "MPEG-2 Stream
 * Encryption Format for HTTP Live Streaming" defines it for ADTS, AC-3 and E-AC-3 frames, by the encryptor of
 * {@link PackedAudioStreams} written from that definition: every encrypted playlist (key rotation, the media
 * sequence number as the vector, an explicit {@code IV}) must give the packets of the same segments written clear,
 * and ffmpeg's HLS demuxer, which decrypts SAMPLE-AES packed audio, must read the encrypted AAC segments to the
 * packets it reads from the clear ones.
 * Also reads packed audio encrypted whole with AES-128, whose ID3 tags are found once the segments are decrypted, and
 * WebVTT segments under SAMPLE-AES and AES-128 keys.
 */
@DisplayName("HLS encrypted packed audio and WebVTT segments")
class HlsPackedAudioEncryptionTest {
    private static final byte[] KEY_A = HexFormat.of().parseHex("8899aabbccddeeff0011223344556677");
    private static final byte[] KEY_B = HexFormat.of().parseHex("0123456789abcdeffedcba9876543210");
    private static final byte[] IV_B = HexFormat.of().parseHex("f0e1d2c3b4a5968778695a4b3c2d1e0f");
    private static final long FIRST_SEQUENCE = 7;
    private static final int SEGMENTS = 4;
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    /** The files of a presentation: a playlist and the files it names. */
    private record Presentation(String playlist, Map<String, byte[]> files) {
        Presentation with(String name, byte[] content) {
            var copy = new HashMap<>(files);
            copy.put(name, content);
            return new Presentation(playlist, copy);
        }
    }

    /**
     * Writes the frames as packed audio segments, clear or encrypted: the first {@code rotation} segments under one
     * key with their sequence numbers as vectors, the others under a second key with an explicit vector.
     */
    private static Presentation presentation(Kind kind, List<List<byte[]>> frames, boolean encrypted, int rotation,
                                             long timestamp) {
        var files = new HashMap<String, byte[]>();
        var playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:5\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:"
                + FIRST_SEQUENCE + "\n");
        var per = (frames.size() + SEGMENTS - 1) / SEGMENTS;
        for (var segment = 0; segment < SEGMENTS; segment++) {
            byte[] key = null;
            byte[] iv = null;
            if (encrypted && segment < rotation) {
                key = KEY_A;
                iv = sequenceIv(FIRST_SEQUENCE + segment);
                if (segment == 0) {
                    playlist.append("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"a.key\"\n");
                    files.put("a.key", KEY_A);
                }
            } else if (encrypted) {
                key = KEY_B;
                iv = IV_B;
                if (segment == rotation) {
                    playlist.append("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"keys/b.key\",IV=0x")
                            .append(HexFormat.of().formatHex(IV_B)).append(",KEYFORMAT=\"identity\"\n");
                    files.put("keys/b.key", KEY_B);
                }
            }
            // the later segments' timestamps are not read: a joined stream needs the first segment's alone
            var name = "s" + segment + "." + kind.extension;
            files.put(name, PackedAudioStreams.segment(kind, frames.subList(Math.min(frames.size(), segment * per),
                    Math.min(frames.size(), (segment + 1) * per)), timestamp + segment * 90_000L, key, iv));
            playlist.append("#EXTINF:1,\n").append(name).append('\n');
        }
        playlist.append("#EXT-X-ENDLIST\n");
        return new Presentation(playlist.toString(), files);
    }

    private static byte[] sequenceIv(long sequence) {
        var iv = new byte[16];
        for (var index = 0; index < 8; index++) {
            iv[15 - index] = (byte) (sequence >>> (8 * index));
        }
        return iv;
    }

    private static DemuxerOptions options(Map<String, byte[]> files) {
        DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                .map(MediaSource::of);
        return DemuxerOptions.builder().dataReferences(resolver).build();
    }

    private record Dump(Codec codec, List<Packet> packets) {
    }

    private static Dump read(String playlist, Map<String, byte[]> files) throws IOException, MediaException,
            InterruptedException {
        try (var demuxer = new HlsDemuxer(MediaSource.of(playlist.getBytes(StandardCharsets.UTF_8)), options(files))) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Dump(demuxer.tracks().getFirst().codec(), packets);
        }
    }

    /** Opens a demuxer over a playlist and closes it, reading no packet. */
    private static void open(String playlist, Map<String, byte[]> files) throws IOException, MediaException,
            InterruptedException {
        new HlsDemuxer(MediaSource.of(playlist.getBytes(StandardCharsets.UTF_8)), options(files)).close();
    }

    private static Dump read(Presentation presentation) throws IOException, MediaException, InterruptedException {
        return read(presentation.playlist(), presentation.files());
    }

    private static void assertSame(Dump expected, Dump actual) {
        assertEquals(expected.codec(), actual.codec());
        assertEquals(expected.packets().size(), actual.packets().size());
        for (var index = 0; index < expected.packets().size(); index++) {
            var want = expected.packets().get(index);
            var got = actual.packets().get(index);
            assertEquals(want.pts(), got.pts(), "packet " + index);
            assertEquals(want.duration(), got.duration(), "packet " + index);
            assertArrayEquals(want.data(), got.data(), "packet " + index);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("decrypt each SAMPLE-AES segment with its key and vector to the clear segments")
    void sampleAes(Kind kind) throws IOException, MediaException, InterruptedException {
        var frames = PackedAudioStreams.frames(kind);
        var clear = read(presentation(kind, frames, false, 0, 900_000));
        assertEquals(kind == Kind.AAC ? Codec.AAC : kind == Kind.AC3 ? Codec.AC3 : Codec.EAC3, clear.codec());
        assertTrue(clear.packets().size() >= 2 * SEGMENTS, clear.packets().size() + " packets");
        var encrypted = presentation(kind, frames, true, SEGMENTS / 2, 900_000);
        assertSame(clear, read(encrypted));
        // a playlist that names the first sequence number one higher decrypts the first key's segments with the
        // wrong vectors: AAC to noise, AC-3 and E-AC-3 to syncframes that fail their CRC check
        var shifted = encrypted.playlist().replace("#EXT-X-MEDIA-SEQUENCE:" + FIRST_SEQUENCE,
                "#EXT-X-MEDIA-SEQUENCE:" + (FIRST_SEQUENCE + 1));
        if (kind == Kind.AAC) {
            var noise = read(shifted, encrypted.files());
            assertEquals(clear.packets().size(), noise.packets().size());
            assertNotEquals(Arrays.toString(clear.packets().getFirst().data()),
                    Arrays.toString(noise.packets().getFirst().data()));
            assertArrayEquals(clear.packets().getLast().data(), noise.packets().getLast().data());
        } else {
            // the first segment's syncframe is checked when the demuxer opens, before any packet is read
            assertThrows(MediaException.Malformed.class, () -> open(shifted, encrypted.files()));
            assertThrows(MediaException.Malformed.class, () -> read(shifted, encrypted.files()));
            // and a key file holding the first key in place of the second fails on the second key's segments
            assertThrows(MediaException.Malformed.class, () -> read(encrypted.with("keys/b.key", KEY_A)));
        }
    }

    @Test
    @DisplayName("take the key from the options, and reject unknown keys and audio types")
    void keysAndRejections() throws IOException, MediaException, InterruptedException {
        var frames = PackedAudioStreams.frames(Kind.AC3);
        var clear = read(presentation(Kind.AC3, frames, false, 0, 0));
        var encrypted = presentation(Kind.AC3, frames, true, SEGMENTS, 0);
        // the options' key wins over the identity URI
        var keyed = options(encrypted.with("a.key", KEY_B).files()).toBuilder()
                .decryptionKeys(com.github.auties00.smalt.container.DecryptionKeys.single(KEY_A)).build();
        try (var demuxer = new HlsDemuxer(MediaSource.of(encrypted.playlist().getBytes(StandardCharsets.UTF_8)),
                keyed)) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            assertSame(clear, new Dump(demuxer.tracks().getFirst().codec(), packets));
        }
        var missing = new HashMap<>(encrypted.files());
        missing.remove("a.key");
        assertThrows(MediaException.Unsupported.class, () -> read(new Presentation(encrypted.playlist(), missing)));
        // an audio setup that names AAC over AC-3 frames
        var mislabeled = new HashMap<String, byte[]>();
        for (var file : encrypted.files().entrySet()) {
            mislabeled.put(file.getKey(), replace(file.getValue(), "zac3", "zaac"));
        }
        assertThrows(MediaException.Malformed.class, () -> read(encrypted.playlist(), mislabeled));
        var unknown = new HashMap<String, byte[]>();
        for (var file : encrypted.files().entrySet()) {
            unknown.put(file.getKey(), replace(file.getValue(), "zac3", "zxyz"));
        }
        assertThrows(MediaException.Unsupported.class, () -> read(encrypted.playlist(), unknown));
        // SAMPLE-AES defines no encryption of MPEG audio
        var mp3 = Files.readAllBytes(SAMPLES.resolve("mp3").resolve("cbr.mp3"));
        var files = Map.of("a.key", KEY_A, "s0.mp3", mp3);
        assertThrows(MediaException.Unsupported.class, () -> open("#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"a.key\"\n#EXTINF:1,\ns0.mp3\n#EXT-X-ENDLIST\n", files));
    }

    private static byte[] replace(byte[] data, String from, String to) {
        var needle = from.getBytes(StandardCharsets.US_ASCII);
        var copy = data.clone();
        for (var at = 0; at + needle.length <= copy.length; at++) {
            if (Arrays.equals(copy, at, at + needle.length, needle, 0, needle.length)) {
                System.arraycopy(to.getBytes(StandardCharsets.US_ASCII), 0, copy, at, needle.length);
            }
        }
        return copy;
    }

    /**
     * Encrypts a file whole with AES-128 in CBC mode and PKCS#7 padding.
     */
    private static byte[] aes128(byte[] data, byte[] key, byte[] iv) {
        try {
            var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    @DisplayName("time AES-128 packed audio by the ID3 tags of the decrypted segments")
    void aes128() throws IOException, MediaException, InterruptedException {
        var frames = PackedAudioStreams.frames(Kind.AAC);
        var first = presentation(Kind.AAC, frames, false, 0, 900_000);
        var second = presentation(Kind.AAC, frames, false, 0, 900_000 + 135_000);
        var files = new HashMap<String, byte[]>();
        files.put("k.key", KEY_A);
        for (var file : first.files().entrySet()) {
            files.put("a/" + file.getKey(), file.getValue());
        }
        var encrypted = new StringBuilder();
        for (var line : second.playlist().split("\n")) {
            if (line.startsWith("s")) {
                var sequence = FIRST_SEQUENCE + Integer.parseInt(line.substring(1, line.indexOf('.')));
                files.put("b/" + line, aes128(second.files().get(line), KEY_A, sequenceIv(sequence)));
            } else if (line.startsWith("#EXT-X-TARGETDURATION")) {
                encrypted.append(line).append("\n#EXT-X-KEY:METHOD=AES-128,URI=\"../k.key\"\n");
                continue;
            }
            encrypted.append(line).append('\n');
        }
        files.put("a/index.m3u8", first.playlist().getBytes(StandardCharsets.UTF_8));
        files.put("b/index.m3u8", encrypted.toString().getBytes(StandardCharsets.UTF_8));
        var clear = read(first);
        var master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"one\",URI=\"a/index.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"two\",URI=\"b/index.m3u8\"\n";
        DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(
                Path.of(reference.location()).normalize().toString().replace('\\', '/'))).map(MediaSource::of);
        try (var demuxer = new HlsDemuxer(MediaSource.of(master.getBytes(StandardCharsets.UTF_8)),
                DemuxerOptions.builder().dataReferences(resolver).build())) {
            var byTrack = new HashMap<Integer, List<Packet>>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                byTrack.computeIfAbsent(packet.trackId(), ignored -> new ArrayList<>()).add(packet);
            }
            var one = byTrack.get(1);
            var two = byTrack.get(2);
            assertEquals(clear.packets().size(), one.size());
            assertEquals(clear.packets().size(), two.size());
            var timeBase = demuxer.tracks().getFirst().timeBase();
            for (var index = 0; index < one.size(); index++) {
                assertArrayEquals(clear.packets().get(index).data(), two.get(index).data(), "frame " + index);
                // the decrypted segments start one second and a half after the clear ones, by their tags
                assertEquals(timeBase.toMicros(one.get(index).pts()) + 1_500_000,
                        demuxer.tracks().get(1).timeBase().toMicros(two.get(index).pts()), 1, "frame " + index);
            }
        }
    }

    @Test
    @DisplayName("read WebVTT segments under a SAMPLE-AES key as they are, and decrypt AES-128 ones")
    void webVtt() throws IOException, MediaException, InterruptedException {
        var text = ("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n\n"
                + "00:00:00.000 --> 00:00:01.000\nhello\n\n00:00:01.500 --> 00:00:02.000\nworld\n")
                .getBytes(StandardCharsets.UTF_8);
        var clear = read("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\ns0.vtt\n#EXT-X-ENDLIST\n",
                Map.of("s0.vtt", text));
        assertEquals(Codec.WEBVTT, clear.codec());
        assertEquals(2, clear.packets().size());
        var sampleAes = read("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"a.key\"\n"
                + "#EXTINF:2,\ns0.vtt\n#EXT-X-ENDLIST\n", Map.of("s0.vtt", text, "a.key", KEY_A));
        assertSame(clear, sampleAes);
        // a segment whose name does not say WebVTT is recognized by its signature once decrypted
        var aes = read("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:3\n#EXT-X-KEY:METHOD=AES-128,"
                + "URI=\"a.key\"\n#EXTINF:2,\nsegment0\n#EXT-X-ENDLIST\n", Map.of("segment0",
                aes128(text, KEY_A, sequenceIv(3)), "a.key", KEY_A));
        assertSame(clear, aes);
    }

    /**
     * ffmpeg reads AAC alone: its HLS demuxer probes packed AC-3 and E-AC-3 segments before it decrypts them, and its
     * AC-3 probe rejects the encrypted syncframes by their CRC, so it reads no packet of them (ffmpeg 8.0); their
     * decryption is checked by the CRC of every syncframe the clear packets are compared with instead.
     */
    @Test
    @DisplayName("are read by ffmpeg's HLS demuxer to the packets of the clear segments")
    void ffmpegOracle() throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var kind = Kind.AAC;
        var frames = PackedAudioStreams.frames(kind);
        var directory = Scratch.directory("hls-packed-sample-aes").resolve(kind.name());
        var hashes = new HashMap<Boolean, Map<Integer, List<String>>>();
        for (var encrypted : new boolean[]{false, true}) {
            // one key and vector: ffmpeg takes the vector of a SAMPLE-AES packed audio segment from the playlist
            var presentation = presentation(kind, frames, encrypted, 0, 900_000);
            var target = directory.resolve(encrypted ? "encrypted" : "clear");
            Files.createDirectories(target.resolve("keys"));
            for (var file : presentation.files().entrySet()) {
                Files.write(target.resolve(file.getKey()), file.getValue());
            }
            var playlist = target.resolve("index.m3u8");
            Files.writeString(playlist, presentation.playlist());
            hashes.put(encrypted, EncryptedFixtures.ffmpegPacketHashes(playlist, null, List.of(
                    "-allowed_extensions", "ALL", "-protocol_whitelist", "file,crypto,data")));
        }
        var clear = hashes.get(false);
        assertEquals(1, clear.size());
        var want = clear.get(0);
        var got = hashes.get(true).get(0);
        assertTrue(want.size() >= 2 * SEGMENTS, want.size() + " packets");
        assertEquals(want, got);
    }
}

package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.EncryptedFixtures;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.Ebml;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.github.auties00.smalt.container.EncryptedFixtures.KEY;
import static com.github.auties00.smalt.container.EncryptedFixtures.KEY_ID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes the {@code ContentEncodings} of {@link MatroskaMuxerOptions#compression()} and
 * {@link MatroskaMuxerOptions#encryption()} and checks them against independent readers: ffmpeg undoes the zlib and
 * header stripping compressions to the source's packets, the JDK's AES-CTR decrypts the blocks as the WebM encryption
 * format describes them, the {@code ContentEncodings} element equals the one of Chromium's encrypted test file (made
 * by Shaka Packager) for the same key identifier, and the demuxer reads every file back.
 */
@DisplayName("Matroska content encoding muxing")
class MatroskaContentEncodingMuxTest {
    /**
     * An AC-3 elementary stream, whose frames all start with the sync word {@code 0B 77}.
     */
    private static final String AC3 = "apple-hls-bipbop-adv-ts-a2-fileSequence0.ac3";

    /**
     * The clear VP8 and Vorbis file of Chromium's WebM encryption test files.
     */
    private static final String BEAR = "chromium-bear-320x240.webm";

    /**
     * Its encrypted twin, whose tracks are encrypted with {@link EncryptedFixtures#KEY_ID}.
     */
    private static final String BEAR_ENCRYPTED = "chromium-bear-320x240-av_enc-av.webm";

    private record Source(List<Track> tracks, List<Packet> packets) {
        List<Packet> of(int trackId) {
            return packets.stream().filter(packet -> packet.trackId() == trackId).toList();
        }
    }

    private static Source read(Path file) throws IOException, MediaException.Malformed, MediaException,
            InterruptedException {
        try (var demuxer = file.toString().endsWith(".ac3")
                ? new com.github.auties00.smalt.container.internal.Ac3FramesDemuxer(MediaSource.of(file))
                : Containers.openDemuxer(MediaSource.of(file))) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Source(demuxer.tracks(), packets);
        }
    }

    private static byte[] mux(Source source, MatroskaMuxerOptions options) throws Exception {
        return MuxSupport.toMemory(source.tracks(), source.packets(), sink -> new MatroskaMuxer(sink, options));
    }

    private static Map<Integer, List<Packet>> demux(byte[] file, DecryptionKeys keys) throws IOException,
            MediaException, InterruptedException {
        try (var source = MediaSource.of(file);
             var demuxer = new MatroskaDemuxer(source, DemuxerOptions.builder().decryptionKeys(keys).build())) {
            return EncryptedFixtures.packets(demuxer);
        }
    }

    /**
     * Returns the payload of the {@code ContentEncodings} element of each {@code TrackEntry} of a file, in order,
     * {@code null} for an entry without one.
     */
    private static List<byte[]> contentEncodings(byte[] file) throws MediaException.LimitExceeded {
        var result = new ArrayList<byte[]>();
        for (var top : Ebml.children(file, 0, file.length, MediaLimits.DEFAULT)) {
            if (top.id() != EbmlIds.SEGMENT) {
                continue;
            }
            for (var level1 : Ebml.children(file, top.data(), top.end(), MediaLimits.DEFAULT)) {
                if (level1.id() != EbmlIds.TRACKS) {
                    continue;
                }
                for (var entry : Ebml.children(file, level1.data(), level1.end(), MediaLimits.DEFAULT)) {
                    var encodings = Ebml.find(Ebml.children(file, entry.data(), entry.end(), MediaLimits.DEFAULT),
                            EbmlIds.CONTENT_ENCODINGS);
                    result.add(encodings == null ? null : Arrays.copyOfRange(file, encodings.data(), encodings.end()));
                }
                return result;
            }
        }
        return result;
    }

    @Test
    @DisplayName("compresses frames with zlib and header stripping that ffmpeg and the demuxer undo")
    void compression() throws Exception {
        var source = read(Conformance.vector(AC3));
        var track = source.tracks().getFirst().id();
        var expected = source.of(track);
        for (var compression : List.of(MatroskaCompression.zlib(),
                MatroskaCompression.headerStripping(new byte[]{0x0B, 0x77}))) {
            var file = mux(source, MatroskaMuxerOptions.builder().compression(track, compression).build());
            var first = MatroskaStructure.check(file).payloads.getFirst();
            var frame = expected.getFirst().data();
            if (compression.algorithm() == MatroskaCompression.Algorithm.HEADER_STRIPPING) {
                assertArrayEquals(Arrays.copyOfRange(frame, 2, frame.length), first,
                        "a block stores the frame without its sync word");
            } else {
                assertTrue(first.length < frame.length && (first[0] & 0x0F) == 8,
                        "a block stores a deflated zlib stream");
            }
            var read = demux(file, DecryptionKeys.none()).values().iterator().next();
            EncryptedFixtures.assertSameData(compression.toString(), expected, read);
            var saved = MuxSupport.save("content-encoding-" + compression.algorithm() + ".mkv", file);
            assertEquals(EncryptedFixtures.md5s(expected),
                    EncryptedFixtures.ffmpegPacketHashes(saved, null, List.of()).get(0),
                    compression + ": the packets ffmpeg reads");
        }
    }

    @Test
    @DisplayName("rejects a frame without the stripped bytes, compression in WebM and invalid settings")
    void rejects() throws IOException, MediaException.Malformed, MediaException, MediaException.Unsupported,
            InterruptedException {
        var source = read(Conformance.vector(AC3));
        var track = source.tracks().getFirst();
        var options = MatroskaMuxerOptions.builder()
                .compression(track.id(), MatroskaCompression.headerStripping(new byte[]{0x0B, 0x78})).build();
        try (var muxer = new MatroskaMuxer(MediaSink.memory(), options)) {
            muxer.addTrack(track);
            var packet = source.packets().getFirst();
            assertThrows(IllegalArgumentException.class, () -> muxer.writePacket(packet));
        }
        assertThrows(IllegalArgumentException.class, () -> MatroskaMuxerOptions.webm().toBuilder()
                .compression(1, MatroskaCompression.zlib()).build());
        assertThrows(IllegalArgumentException.class, () -> MatroskaCompression.headerStripping(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> WebmEncryption.of(KEY_ID, new byte[15]));
        assertThrows(IllegalArgumentException.class, () -> WebmEncryption.of(new byte[0], KEY));
        assertThrows(IllegalArgumentException.class, () -> WebmEncryption.builder().keyId(KEY_ID).key(KEY)
                .initializationVector(new byte[16]).build());
        assertThrows(IllegalArgumentException.class, () -> WebmEncryption.builder().keyId(KEY_ID).key(KEY)
                .clearLeadMicros(-1).build());
    }

    @Test
    @DisplayName("encrypts audio and video frames that AES-CTR decrypts as the WebM encryption format describes")
    void encryption() throws Exception {
        var source = read(Conformance.vector(BEAR));
        // the vector wraps around after two frames, as in the example of the format's section 4.11.1
        var first = HexFormat.of().parseHex("fffffffffffffffe");
        var encryption = WebmEncryption.builder().keyId(KEY_ID).key(KEY).initializationVector(first).build();
        var file = mux(source, MatroskaMuxerOptions.webm().toBuilder().encryption(encryption).build());
        var structure = MatroskaStructure.check(file);
        var vectors = new HashMap<Long, Long>();
        var seen = new HashMap<Long, Integer>();
        for (var index = 0; index < structure.blocks.size(); index++) {
            var number = structure.blocks.get(index)[2];
            var stored = structure.payloads.get(index);
            assertEquals(1, stored[0], "the signal byte of an encrypted frame");
            var vector = Arrays.copyOfRange(stored, 1, 9);
            var expectedVector = vectors.getOrDefault(number, ByteBuffer.wrap(first).getLong());
            assertArrayEquals(ByteBuffer.allocate(8).putLong(expectedVector).array(), vector,
                    "the initialization vector counts up by one from frame to frame");
            vectors.put(number, expectedVector + 1);
            var counterBlock = Arrays.copyOf(vector, 16);
            var cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(KEY, "AES"), new IvParameterSpec(counterBlock));
            var plain = cipher.doFinal(stored, 9, stored.length - 9);
            var trackId = source.tracks().get((int) number - 1).id();
            var position = seen.merge(number, 1, Integer::sum) - 1;
            assertArrayEquals(source.of(trackId).get(position).data(), plain, "frame " + position + " of track "
                    + trackId);
        }
        var read = demux(file, DecryptionKeys.of(KEY_ID, KEY));
        for (var track : source.tracks()) {
            EncryptedFixtures.assertSameData("track " + track.id(), source.of(track.id()), read.get(track.id()));
        }
    }

    @Test
    @DisplayName("writes the ContentEncodings element of Chromium's encrypted test file, and a clear lead")
    void signaling() throws Exception {
        var source = read(Conformance.vector(BEAR));
        var lead = 500_000L;
        var file = mux(source, MatroskaMuxerOptions.webm().toBuilder()
                .encryption(WebmEncryption.builder().keyId(KEY_ID).key(KEY).clearLeadMicros(lead).build()).build());
        var written = contentEncodings(file);
        var reference = contentEncodings(Files.readAllBytes(Conformance.vector(BEAR_ENCRYPTED)));
        assertEquals(reference.size(), written.size(), "track entries");
        for (var index = 0; index < written.size(); index++) {
            assertNotNull(written.get(index), "track " + index + " has ContentEncodings");
            assertArrayEquals(reference.get(index), written.get(index), "the ContentEncodings of track " + index);
        }
        var structure = MatroskaStructure.check(file);
        for (var index = 0; index < structure.blocks.size(); index++) {
            var micros = structure.blocks.get(index)[3] * structure.timestampScale / 1000;
            assertEquals(micros < lead ? 0 : 1, structure.payloads.get(index)[0], "the signal byte of block " + index);
        }
        var read = demux(file, DecryptionKeys.of(KEY_ID, KEY));
        for (var track : source.tracks()) {
            EncryptedFixtures.assertSameData("track " + track.id(), source.of(track.id()), read.get(track.id()));
        }
    }

    @Test
    @DisplayName("compresses then encrypts a Matroska track, which the demuxer and ffprobe read")
    void layered() throws Exception {
        var source = read(Conformance.vector(AC3));
        var track = source.tracks().getFirst().id();
        var file = mux(source, MatroskaMuxerOptions.builder().compression(track, MatroskaCompression.zlib())
                .encryption(WebmEncryption.of(KEY_ID, KEY)).build());
        var encodings = contentEncodings(file).getFirst();
        assertEquals(2, Ebml.children(encodings, 0, encodings.length, MediaLimits.DEFAULT).size(),
                "a compression and an encryption");
        EncryptedFixtures.assertSameData("zlib then AES-CTR", source.of(track),
                demux(file, DecryptionKeys.of(KEY_ID, KEY)).values().iterator().next());
        var probe = ContainerProbe.probe(MuxSupport.save("content-encoding-zlib-aes.mkv", file));
        assertEquals("ac3", probe.streams().getFirst().codecName());
        assertEquals(source.packets().size(), probe.packetsOf(0).size(), "ffprobe reads every block");
    }
}

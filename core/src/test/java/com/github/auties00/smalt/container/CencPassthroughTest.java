package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.RemuxOptions;
import com.github.auties00.smalt.container.mp4.TrackEncryption;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.SampleEncryption;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.github.auties00.smalt.container.EncryptedFixtures.KEY;
import static com.github.auties00.smalt.container.EncryptedFixtures.KEY_ID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the protection of encrypted MP4 files without their keys and copies their encrypted samples into other
 * files: the {@code pssh}, {@code tenc}, {@code seig} and {@code senc} information the demuxer reports equals GPAC's
 * dump of the MPEG file format conformance file, a copy keeps every sample's encryption, and the copies of
 * Chromium's protected files decrypt, in Smalt and in ffmpeg, to the packets of the clear files.
 */
@DisplayName("Common Encryption passthrough")
class CencPassthroughTest {
    /**
     * The MPEG conformance file whose track changes key every seven samples through seig groups.
     */
    private static final String PSSH_V2 = "mpegff-18_pssh_v2.mp4";

    private static final DemuxerOptions KEEP = DemuxerOptions.builder().keepEncryption(true).build();

    private record Read(List<Track> tracks, Map<Integer, TrackEncryption> encryption,
                        List<ProtectionSystem> systems, Map<Integer, List<Packet>> packets) {
    }

    private static Read read(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file); var demuxer = new Mp4Demuxer(source, KEEP)) {
            var encryption = new java.util.LinkedHashMap<Integer, TrackEncryption>();
            for (var track : demuxer.tracks()) {
                demuxer.trackEncryption(track.id()).ifPresent(value -> encryption.put(track.id(), value));
            }
            var packets = EncryptedFixtures.packets(demuxer);
            return new Read(demuxer.tracks(), encryption, demuxer.protectionSystems(), packets);
        }
    }

    private static Map<Integer, List<Packet>> decrypt(Path file, DecryptionKeys keys) throws IOException,
            MediaException, InterruptedException {
        try (var source = MediaSource.of(file);
             var demuxer = new Mp4Demuxer(source, DemuxerOptions.builder().decryptionKeys(keys).build())) {
            return EncryptedFixtures.packets(demuxer);
        }
    }

    /**
     * Copies every track of a protected file into a fragmented or a progressive file, keeping the encryption.
     */
    private static Path copy(Path input, boolean fragmented, String name) throws IOException, MediaException,
            MediaException.Malformed, Exception, InterruptedException {
        var output = Scratch.directory("cenc-passthrough").resolve(name + (fragmented ? "-frag" : "-prog") + ".mp4");
        try (var source = MediaSource.of(input); var demuxer = new Mp4Demuxer(source, KEEP);
             var sink = MediaSink.of(output)) {
            if (fragmented) {
                try (var muxer = new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.builder()
                        .fragmentMicros(1_000_000).build())) {
                    for (var track : demuxer.tracks()) {
                        muxer.addTrack(track);
                        demuxer.trackEncryption(track.id()).ifPresent(value -> muxer.setEncryption(track.id(), value));
                    }
                    for (var element : demuxer.protectionSystems()) {
                        muxer.addProtectionSystem(element);
                    }
                    Packet packet;
                    while ((packet = demuxer.read()) != null) {
                        muxer.writePacket(packet);
                    }
                    muxer.finish();
                }
            } else {
                try (var muxer = new Mp4Muxer(sink)) {
                    for (var track : demuxer.tracks()) {
                        muxer.addTrack(track);
                        Throwing.ifPresent(demuxer.trackEncryption(track.id()), value -> muxer.setEncryption(track.id(), value));
                    }
                    for (var element : demuxer.protectionSystems()) {
                        muxer.addProtectionSystem(element);
                    }
                    Packet packet;
                    while ((packet = demuxer.read()) != null) {
                        muxer.writePacket(packet);
                    }
                    muxer.finish();
                }
            }
        }
        return output;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return value instanceof List<?> list ? (Map<String, Object>) list.getFirst() : (Map<String, Object>) value;
    }

    private static List<Object> list(Object value) {
        return value instanceof List<?> values ? new ArrayList<>(values) : List.of(value);
    }

    private static byte[] hex(Object value) {
        return HexFormat.of().parseHex(value.toString().substring(2));
    }

    @Test
    @DisplayName("reports the pssh, tenc, seig and senc information GPAC dumps, without the keys")
    void gpacMetadata() throws IOException, MediaException, InterruptedException {
        var dump = object(object(GpacDump.json(Files.readString(Conformance.vector("mpegff-18_pssh_v2_gpac.json"),
                StandardCharsets.UTF_8))).get("IsoMediaFile"));
        var moov = object(dump.get("MovieBox"));
        var read = read(Conformance.vector(PSSH_V2));

        var boxes = list(moov.get("ProtectionSystemHeaderBox"));
        assertEquals(boxes.size(), read.systems().size(), "pssh boxes");
        for (var index = 0; index < boxes.size(); index++) {
            var box = object(boxes.get(index));
            var system = read.systems().get(index);
            var id = hex(box.get("@SystemID"));
            assertEquals(HexFormat.of().formatHex(id), system.systemId().toString().replace("-", ""), "system ID");
            assertEquals(Integer.parseInt(box.get("@Version").toString()), system.version(), "version");
            var keys = box.containsKey("PSSHKey") ? list(box.get("PSSHKey")) : List.of();
            assertEquals(keys.size(), system.keyIds().size(), "key IDs");
            for (var key = 0; key < keys.size(); key++) {
                assertArrayEquals(hex(object(keys.get(key)).get("@KID")), system.keyIds().get(key), "KID " + key);
            }
            assertArrayEquals(hex(object(box.get("PSSHData")).get("@value")), system.data(), "data");
            assertEquals(Integer.parseInt(box.get("@Size").toString()), system.toBox().length, "box size");
        }

        var trak = object(moov.get("TrackBox"));
        var stbl = object(object(object(trak.get("MediaBox")).get("MediaInformationBox")).get("SampleTableBox"));
        var entry = object(object(stbl.get("SampleDescriptionBox")).get("MPEGVisualSampleDescriptionBox"));
        var tenc = object(object(object(entry.get("ProtectionSchemeInfoBox")).get("SchemeInformationBox"))
                .get("TrackEncryptionBox"));
        assertEquals(1, read.tracks().size());
        var encryption = read.encryption().get(read.tracks().getFirst().id());
        assertEquals("avc1", encryption.originalFormat());
        assertEquals(com.github.auties00.smalt.container.mp4.CommonEncryption.Scheme.CENC, encryption.scheme());
        assertEquals("1".equals(tenc.get("@isEncrypted")), encryption.defaultProtected());
        assertEquals(Integer.parseInt(tenc.get("@IV_size").toString()), encryption.perSampleIvSize());
        assertArrayEquals(hex(tenc.get("@KID")), encryption.defaultKeyId());
        assertTrue(encryption.constantIv().isEmpty());

        // the key of each sample is the KID of its seig group, the tenc KID outside the groups
        var groups = list(object(stbl.get("SampleGroupDescriptionBox")).get("CENCSampleEncryptionGroupEntry"));
        var keyIds = new ArrayList<byte[]>();
        for (var run : list(object(stbl.get("SampleGroupBox")).get("SampleGroupBoxEntry"))) {
            var count = Integer.parseInt(object(run).get("@sample_count").toString());
            var group = Integer.parseInt(object(run).get("@group_description_index").toString());
            for (var sample = 0; sample < count; sample++) {
                keyIds.add(group == 0 ? hex(tenc.get("@KID")) : hex(object(groups.get(group - 1)).get("@KID")));
            }
        }
        var entries = list(object(trak.get("SampleEncryptionBox")).get("SampleEncryptionEntry"));
        var packets = read.packets().values().iterator().next();
        assertEquals(entries.size(), packets.size(), "samples");
        for (var index = 0; index < entries.size(); index++) {
            var expected = object(entries.get(index));
            var actual = packets.get(index).sideData().encryption().orElseThrow();
            assertEquals("cenc", actual.scheme());
            assertArrayEquals(hex(expected.get("@IV")), actual.iv(), "IV of sample " + index);
            assertFalse(actual.constantIv());
            assertArrayEquals(keyIds.get(index), actual.keyId(), "KID of sample " + index);
            var subsamples = expected.containsKey("SubSampleEncryptionEntry")
                    ? list(expected.get("SubSampleEncryptionEntry")) : List.of();
            assertEquals(subsamples.size(), actual.subsamples().size(), "subsamples of sample " + index);
            var covered = 0L;
            for (var pair = 0; pair < subsamples.size(); pair++) {
                var subsample = object(subsamples.get(pair));
                assertEquals(new SampleEncryption.Subsample(Integer.parseInt(subsample.get("@NumClearBytes").toString()),
                                Long.parseLong(subsample.get("@NumEncryptedBytes").toString())),
                        actual.subsamples().get(pair), "subsample " + pair + " of sample " + index);
                covered += actual.subsamples().get(pair).clearBytes() + actual.subsamples().get(pair).protectedBytes();
            }
            assertEquals(packets.get(index).data().length, covered, "sample " + index + " size");
        }
    }

    @ParameterizedTest(name = "fragmented {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("copies the encrypted samples, their encryption and the pssh boxes of a file whose keys rotate")
    void roundTrip(boolean fragmented) throws IOException, MediaException, Exception, InterruptedException {
        var input = Conformance.vector(PSSH_V2);
        var output = copy(input, fragmented, "pssh-v2");
        Validators.assertValidIsoBmff(output);
        var expected = read(input);
        var actual = read(output);
        assertEquals(expected.systems(), actual.systems(), "pssh boxes");
        assertEquals(List.copyOf(expected.encryption().values()), List.copyOf(actual.encryption().values()), "tenc");
        var want = expected.packets().values().iterator().next();
        var got = actual.packets().values().iterator().next();
        EncryptedFixtures.assertSamePackets("pssh_v2", want, got);
        for (var index = 0; index < want.size(); index++) {
            assertEquals(want.get(index).sideData().encryption(), got.get(index).sideData().encryption(),
                    "encryption of sample " + index);
        }
    }

    @ParameterizedTest(name = "{0} fragmented {2}")
    @CsvSource({
            "bear-640x360-v_frag-cenc.mp4, bear-640x360-v_frag.mp4, true",
            "bear-640x360-v_frag-cenc.mp4, bear-640x360-v_frag.mp4, false",
            "bear-640x360-v_frag-cbc1.mp4, bear-640x360-v_frag.mp4, false",
            "bear-640x360-v_frag-cens.mp4, bear-640x360-v_frag.mp4, true",
            "bear-640x360-v_frag-cbcs.mp4, bear-640x360-v_frag.mp4, true",
            "bear-640x360-v_frag-cbcs.mp4, bear-640x360-v_frag.mp4, false",
            "bear-640x360-a_frag-cbcs.mp4, bear-640x360-a_frag.mp4, false",
            "bear-640x360-v_frag-cenc-mdat.mp4, bear-640x360-v_frag.mp4, false",
    })
    @DisplayName("copies Chromium's protected files into files Smalt and ffmpeg decrypt to the clear packets")
    void decryptsAfterCopy(String encrypted, String clear, boolean fragmented) throws IOException, MediaException,
            Exception, InterruptedException {
        // the copies are not validated: they keep the avcC of Chromium's files, which lacks the chroma format and
        // bit depth fields of the High profile that the validator asks for. ffmpeg cannot check them: Shaka Packager
        // stores the clear first samples of these files under a clear sample description, which a copy replaces
        // with a seig group that declares them unprotected (ISO/IEC 23001-7 clause 6, as key rotation does), and
        // ffmpeg 8.0 reads no seig group; ffmpegAfterCopy checks copies of files whose samples are all protected
        var input = Conformance.vector("chromium-" + encrypted);
        var output = copy(input, fragmented, encrypted);
        var expected = decrypt(Conformance.vector("chromium-" + clear), DecryptionKeys.none()).values().iterator()
                .next();
        var actual = decrypt(output, DecryptionKeys.of(KEY_ID, KEY)).values().iterator().next();
        EncryptedFixtures.assertSameData(encrypted, expected, actual);
    }

    /**
     * The key FATE's mov tests decrypt their encrypted samples with.
     */
    private static final byte[] FATE_KEY = HexFormat.of().parseHex("12345678901234567890123456789012");

    /**
     * Encrypts a clip with the fragmented muxer, every sample protected.
     */
    private static Path encrypted(com.github.auties00.smalt.container.mp4.CommonEncryption.Scheme scheme)
            throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var clear = com.github.auties00.smalt.testkit.Fixtures.testVideo("mp4", 320, 192, 2, List.of("-c:v", "libx264",
                "-profile:v", "high", "-bf", "2", "-c:a", "aac", "-b:a", "96k"));
        var output = Scratch.directory("cenc-passthrough").resolve("source-" + scheme + ".mp4");
        var encryption = com.github.auties00.smalt.container.mp4.CommonEncryption.builder().scheme(scheme)
                .keyId(KEY_ID).key(KEY).build();
        try (var source = MediaSource.of(clear); var demuxer = new Mp4Demuxer(source); var sink = MediaSink.of(output);
             var muxer = new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.builder().encryption(encryption)
                     .build())) {
            for (var element : demuxer.tracks()) {
                muxer.addTrack(element);
            }
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return output;
    }

    @ParameterizedTest(name = "{0} fragmented {1}")
    @CsvSource({"CENC, true", "CENC, false", "CBCS, true", "CBCS, false", "fate-mov-mov-tenc-only-encrypted.mp4, true",
            "fate-mov-mov-tenc-only-encrypted.mp4, false"})
    @DisplayName("copies files whose samples are all protected into files ffmpeg decrypts as it decrypts them")
    void ffmpegAfterCopy(String source, boolean fragmented) throws IOException, MediaException, Exception,
            InterruptedException {
        var fate = source.startsWith("fate-");
        var input = fate ? Conformance.vector(source)
                : encrypted(com.github.auties00.smalt.container.mp4.CommonEncryption.Scheme.valueOf(source));
        var key = fate ? FATE_KEY : KEY;
        var output = copy(input, fragmented, "ffmpeg-" + source);
        if (!fate) {
            Validators.assertValidIsoBmff(output);
        }
        var expected = EncryptedFixtures.ffmpegPacketHashes(input, key, List.of());
        assertEquals(expected, EncryptedFixtures.ffmpegPacketHashes(output, key, List.of()), "ffmpeg's decryption");
        var keys = DecryptionKeys.single(key);
        var want = decrypt(input, keys);
        var got = decrypt(output, keys);
        assertEquals(want.size(), got.size(), "tracks");
        var tracks = new ArrayList<>(got.values());
        var index = 0;
        for (var packets : want.values()) {
            EncryptedFixtures.assertSameData(source + " track " + index, packets, tracks.get(index++));
        }
    }

    @ParameterizedTest(name = "{0} fragmented {2}")
    @CsvSource({
            "bear-640x360-v_frag-cenc-key_rotation.mp4, bear-640x360-v_frag.mp4, true",
            "bear-640x360-v_frag-cenc-key_rotation.mp4, bear-640x360-v_frag.mp4, false",
            "bear-640x360-a_frag-cenc-key_rotation.mp4, bear-640x360-a_frag.mp4, false",
    })
    @DisplayName("keeps the key of each sample of a file whose keys rotate")
    void keyRotation(String encrypted, String clear, boolean fragmented) throws IOException, MediaException, Exception,
            InterruptedException {
        var input = Conformance.vector("chromium-" + encrypted);
        var output = copy(input, fragmented, encrypted);
        var expected = decrypt(Conformance.vector("chromium-" + clear), DecryptionKeys.none()).values().iterator()
                .next();
        var actual = decrypt(output, EncryptedFixtures.rotatedKeys()).values().iterator().next();
        EncryptedFixtures.assertSameData(encrypted, expected, actual);
        var original = read(input);
        var copied = read(output);
        assertArrayEquals(new byte[16], copied.encryption().values().iterator().next().defaultKeyId(),
                "the all-zero default key ID of the tenc box");
        var want = original.packets().values().iterator().next();
        var got = copied.packets().values().iterator().next();
        for (var index = 0; index < want.size(); index++) {
            var encryption = got.get(index).sideData().encryption().orElseThrow();
            assertEquals(want.get(index).sideData().encryption().orElseThrow(), encryption, "sample " + index);
            assertFalse(java.util.Arrays.equals(new byte[16], encryption.keyId()), "the key of seig group");
        }
    }

    @Test
    @DisplayName("remuxes a protected file into a fast-start MP4 that keeps the encryption")
    void remux() throws IOException, MediaException, InterruptedException {
        var input = encrypted(com.github.auties00.smalt.container.mp4.CommonEncryption.Scheme.CBCS);
        var output = Scratch.directory("cenc-passthrough").resolve("remux-cbcs.mp4");
        try (var source = MediaSource.of(input); var sink = MediaSink.of(output)) {
            var result = Mp4Remuxer.remux(source, sink, RemuxOptions.builder().keepEncryption(true).build());
            assertEquals(2, result.tracks().size());
        }
        try (var source = MediaSource.of(output)) {
            assertTrue(Mp4Remuxer.isFastStart(source), "fast start");
        }
        Validators.assertValidIsoBmff(output);
        assertEquals(EncryptedFixtures.ffmpegPacketHashes(input, KEY, List.of()),
                EncryptedFixtures.ffmpegPacketHashes(output, KEY, List.of()), "ffmpeg's decryption");
        var systems = read(output).systems();
        assertEquals(read(input).systems(), systems, "the pssh boxes of the input");
        assertThrows(com.github.auties00.smalt.exception.MediaException.MissingKey.class, () -> {
            try (var source = MediaSource.of(input); var sink = MediaSink.memory()) {
                Mp4Remuxer.remux(source, sink);
            }
        }, "a protected input without keys or passthrough");
    }

    @Test
    @DisplayName("rejects encryption set too late and a sample of another scheme")
    void rejects() throws IOException, MediaException.Malformed, MediaException, InterruptedException {
        var input = read(Conformance.vector("chromium-bear-640x360-v_frag-cbcs.mp4"));
        var track = input.tracks().getFirst();
        var encryption = input.encryption().get(track.id());
        var packet = input.packets().get(track.id()).getFirst();
        try (var muxer = new FragmentedMp4Muxer(MediaSink.memory())) {
            muxer.addTrack(track);
            muxer.setEncryption(track.id(), encryption);
            var other = SampleEncryption.of("cenc", 0, 0, KEY_ID, new byte[8], false, List.of());
            var wrong = packet.withSideData(packet.sideData().toBuilder().encryption(other).build());
            assertThrows(IllegalArgumentException.class, () -> muxer.setEncryption(track.id() + 1, encryption));
            assertThrows(IllegalArgumentException.class, () -> muxer.writePacket(wrong));
        }
        try (var muxer = new Mp4Muxer(MediaSink.memory())) {
            muxer.addTrack(track);
            muxer.writePacket(packet.withSideData(packet.sideData().toBuilder().encryption(null).build()));
            assertThrows(IllegalStateException.class, () -> muxer.setEncryption(track.id(), encryption));
        }
        try (var source = MediaSource.of(Conformance.vector("chromium-bear-640x360-v_frag-cbcs.mp4"));
             var demuxer = new Mp4Demuxer(source)) {
            throw new AssertionError("demuxed " + demuxer.tracks() + " without keys");
        } catch (com.github.auties00.smalt.exception.MediaException.MissingKey expected) {
            assertEquals(16, expected.keyId().orElseThrow().length);
        }
    }

    @Test
    @DisplayName("parses and writes pssh boxes")
    void protectionSystem() {
        var keyIds = List.of(KEY_ID, new byte[16]);
        var system = ProtectionSystem.of(ProtectionSystem.WIDEVINE, keyIds, new byte[]{1, 2, 3});
        assertEquals(1, system.version());
        var box = system.toBox();
        assertEquals(32 + 4 + 32 + 3, box.length);
        assertEquals(system, ProtectionSystem.parse(box));
        assertEquals(0, ProtectionSystem.of(ProtectionSystem.PLAYREADY, List.of(), new byte[0]).version());
        box[box.length - 4] = 9;
        assertThrows(IllegalArgumentException.class, () -> ProtectionSystem.parse(box));
        assertThrows(IllegalArgumentException.class, () -> ProtectionSystem.parse(new byte[31]));
        assertThrows(IllegalArgumentException.class, () -> ProtectionSystem.of(ProtectionSystem.COMMON,
                List.of(new byte[8]), new byte[0]));
    }
}

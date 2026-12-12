package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.EncryptedFixtures;
import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.SampleEncryption;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encrypts with a key per track, with keys that rotate, into progressive MP4 files and as PIFF, and checks each file
 * against the clear packets it was made from: the demuxer decrypts it back to them, ffmpeg's decryption agrees where
 * ffmpeg reads the signaling (it applies its one key to every sample and reads no {@code seig} group), and the
 * demuxer reports the keys and headers the settings asked for.
 */
@DisplayName("Common Encryption keys, progressive files and PIFF")
class CencKeysTest {
    private static final byte[] AUDIO_KEY_ID = HexFormat.of().parseHex("a1b2c3d4e5f60718293a4b5c6d7e8f90");
    private static final byte[] AUDIO_KEY = HexFormat.of().parseHex("1f2e3d4c5b6a79880796a5b4c3d2e1f0");
    private static final byte[] VIDEO_KEY_ID = HexFormat.of().parseHex("0f1e2d3c4b5a69788796a5b4c3d2e1f0");
    private static final byte[] VIDEO_KEY = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");

    /**
     * The key of a crypto period of the rotation tests: the identifier and the key carry the period and the track.
     */
    private static CommonEncryption.Key periodKey(int trackId, long period) {
        var keyId = VIDEO_KEY_ID.clone();
        var key = VIDEO_KEY.clone();
        keyId[15] = (byte) (period * 16 + trackId);
        key[15] = (byte) (period * 16 + trackId);
        var widevine = ProtectionSystem.of(ProtectionSystem.WIDEVINE, List.of(keyId), new byte[]{(byte) period});
        return CommonEncryption.Key.of(keyId, key, List.of(widevine));
    }

    private static DecryptionKeys periodKeys() {
        var keys = new LinkedHashMap<String, String>();
        for (var period = -1; period < 8; period++) {
            for (var trackId = 1; trackId <= 2; trackId++) {
                var key = periodKey(trackId, period);
                keys.put(HexFormat.of().formatHex(key.keyId()), HexFormat.of().formatHex(key.key()));
            }
        }
        return DecryptionKeys.ofHex(keys);
    }

    private record Demuxed(List<Track> tracks, Map<Integer, List<Packet>> packets) {
    }

    private static Demuxed demux(java.nio.file.Path file, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        try (var source = MediaSource.of(file); var demuxer = new Mp4Demuxer(source, options)) {
            return new Demuxed(demuxer.tracks(), EncryptedFixtures.packets(demuxer));
        }
    }

    private static Demuxed decrypt(java.nio.file.Path file, DecryptionKeys keys) throws IOException, MediaException,
            InterruptedException {
        return demux(file, DemuxerOptions.builder().decryptionKeys(keys).build());
    }

    private static java.nio.file.Path clip() throws IOException {
        return Fixtures.testVideo("mp4", 320, 192, 3, List.of("-c:v", "libx264", "-profile:v", "high", "-bf", "2",
                "-g", "30", "-c:a", "aac", "-b:a", "96k"));
    }

    /**
     * Writes the packets of a clear file into a fragmented or progressive file, encrypted as given or clear.
     */
    private static java.nio.file.Path write(java.nio.file.Path clear, CommonEncryption encryption, boolean fragmented,
                                            boolean fastStart, String name) throws Exception {
        var output = Scratch.directory("cenc-keys").resolve(name + ".mp4");
        var input = decrypt(clear, DecryptionKeys.none());
        try (var sink = MediaSink.of(output)) {
            if (fragmented) {
                var options = FragmentedMp4MuxerOptions.builder().fragmentMicros(1_000_000);
                if (encryption != null) {
                    options.encryption(encryption);
                }
                try (var muxer = new FragmentedMp4Muxer(sink, options.build())) {
                    for (var element : input.tracks()) {
                        muxer.addTrack(element);
                    }
                    copyPackets(clear, muxer::writePacket);
                    muxer.finish();
                }
            } else {
                var options = Mp4MuxerOptions.builder().fastStart(fastStart);
                if (encryption != null) {
                    options.encryption(encryption);
                }
                try (var muxer = new Mp4Muxer(sink, options.build())) {
                    for (var element : input.tracks()) {
                        muxer.addTrack(element);
                    }
                    copyPackets(clear, muxer::writePacket);
                    muxer.finish();
                }
            }
        }
        return output;
    }

    private static void copyPackets(java.nio.file.Path clear, Throwing.Consumer<Packet> sink)
            throws Exception {
        try (var source = MediaSource.of(clear); var demuxer = new Mp4Demuxer(source)) {
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                sink.accept(packet);
            }
        }
    }

    private static int trackOf(List<Track> tracks, Class<? extends Track> kind) {
        return tracks.stream().filter(kind::isInstance).findFirst().orElseThrow().id();
    }

    private static void assertDecrypts(Demuxed expected, Demuxed actual, String label) {
        assertEquals(expected.tracks().size(), actual.tracks().size(), label + ": tracks");
        for (var index = 0; index < expected.tracks().size(); index++) {
            EncryptedFixtures.assertSamePackets(label + " track " + index,
                    expected.packets().get(expected.tracks().get(index).id()),
                    actual.packets().get(actual.tracks().get(index).id()));
        }
    }

    @ParameterizedTest(name = "fragmented {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("encrypts each track with its own key")
    void trackKeys(boolean fragmented) throws Exception {
        var clear = clip();
        var tracks = decrypt(clear, DecryptionKeys.none()).tracks();
        var videoId = trackOf(tracks, VideoTrack.class);
        var audioId = trackOf(tracks, AudioTrack.class);
        var encryption = CommonEncryption.builder().keyId(AUDIO_KEY_ID).key(AUDIO_KEY)
                .trackKey(videoId, CommonEncryption.Key.of(VIDEO_KEY_ID, VIDEO_KEY)).build();
        var name = "track-keys-" + fragmented;
        var encrypted = write(clear, encryption, fragmented, true, name);
        var plain = write(clear, null, fragmented, true, name + "-clear");
        Validators.assertValidIsoBmff(encrypted);
        var both = DecryptionKeys.ofHex(Map.of(HexFormat.of().formatHex(AUDIO_KEY_ID), HexFormat.of()
                .formatHex(AUDIO_KEY), HexFormat.of().formatHex(VIDEO_KEY_ID), HexFormat.of().formatHex(VIDEO_KEY)));
        assertDecrypts(decrypt(plain, DecryptionKeys.none()), decrypt(encrypted, both), name);
        assertThrows(MediaException.MissingKey.class, () -> decrypt(encrypted, DecryptionKeys.of(AUDIO_KEY_ID,
                AUDIO_KEY)), "the video key is needed");
        try (var source = MediaSource.of(encrypted); var demuxer = new Mp4Demuxer(source,
                DemuxerOptions.builder().keepEncryption(true).build())) {
            assertArrayEquals(VIDEO_KEY_ID, demuxer.trackEncryption(videoId).orElseThrow().defaultKeyId());
            assertArrayEquals(AUDIO_KEY_ID, demuxer.trackEncryption(audioId).orElseThrow().defaultKeyId());
            var common = demuxer.protectionSystems().stream()
                    .filter(system -> system.systemId().equals(ProtectionSystem.COMMON)).findFirst().orElseThrow();
            assertEquals(2, common.keyIds().size(), "the common pssh lists both keys");
        }
        // ffmpeg applies its one key to every track: each key decrypts its own track
        var expected = EncryptedFixtures.ffmpegPacketHashes(plain, null, List.of());
        var videoIndex = tracks.indexOf(tracks.stream().filter(VideoTrack.class::isInstance).findFirst().orElseThrow());
        var withVideoKey = EncryptedFixtures.ffmpegPacketHashes(encrypted, VIDEO_KEY, List.of());
        var withAudioKey = EncryptedFixtures.ffmpegPacketHashes(encrypted, AUDIO_KEY, List.of());
        assertEquals(expected.get(videoIndex), withVideoKey.get(videoIndex), "the video track in ffmpeg");
        assertEquals(expected.get(1 - videoIndex), withAudioKey.get(1 - videoIndex), "the audio track in ffmpeg");
        assertFalse(expected.get(videoIndex).equals(withAudioKey.get(videoIndex)), "the audio key on the video");
    }

    @ParameterizedTest(name = "{0} fast start {1}")
    @CsvSource({"CENC, true", "CBC1, true", "CENS, true", "CBCS, true", "CENC, false", "CBCS, false"})
    @DisplayName("encrypts a progressive file, its auxiliary information in the sample table")
    void progressive(CommonEncryption.Scheme scheme, boolean fastStart) throws Exception {
        var clear = clip();
        var encryption = CommonEncryption.builder().scheme(scheme).keyId(VIDEO_KEY_ID).key(VIDEO_KEY).build();
        var name = "progressive-" + scheme + "-" + fastStart;
        var encrypted = write(clear, encryption, false, fastStart, name);
        var plain = write(clear, null, false, fastStart, name + "-clear");
        Validators.assertValidIsoBmff(encrypted);
        assertDecrypts(decrypt(plain, DecryptionKeys.none()), decrypt(encrypted, DecryptionKeys.of(VIDEO_KEY_ID,
                VIDEO_KEY)), name);
        var expected = EncryptedFixtures.ffmpegPacketHashes(plain, null, List.of());
        var actual = EncryptedFixtures.ffmpegPacketHashes(encrypted, VIDEO_KEY, List.of());
        if (scheme == CommonEncryption.Scheme.CENS) {
            // ffmpeg decrypts the last partial block of whole-sample cens audio, which the pattern leaves clear
            var video = trackOf(decrypt(plain, DecryptionKeys.none()).tracks(), VideoTrack.class) - 1;
            expected.keySet().retainAll(List.of(video));
            actual.keySet().retainAll(List.of(video));
        }
        assertEquals(expected, actual, "ffmpeg's decryption");
    }

    @ParameterizedTest(name = "fragmented {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("rotates the keys every crypto period through seig groups")
    void keyRotation(boolean fragmented) throws Exception {
        var clear = clip();
        var encryption = CommonEncryption.builder().keyRotation(1_000_000, CencKeysTest::periodKey).build();
        var name = "rotation-" + fragmented;
        var encrypted = write(clear, encryption, fragmented, true, name);
        var plain = write(clear, null, fragmented, true, name + "-clear");
        Validators.assertValidIsoBmff(encrypted);
        var expected = decrypt(plain, DecryptionKeys.none());
        assertDecrypts(expected, decrypt(encrypted, periodKeys()), name);
        // the key of each sample is the one of the crypto period of the decoding timestamp of its packet
        var periods = new java.util.HashMap<Integer, List<Long>>();
        for (var track : expected.tracks()) {
            var list = new ArrayList<Long>();
            for (var packet : expected.packets().get(track.id())) {
                list.add(Math.floorDiv(track.timeBase().toMicros(packet.dts()), 1_000_000L));
            }
            periods.put(track.id(), list);
        }
        try (var source = MediaSource.of(encrypted); var demuxer = new Mp4Demuxer(source,
                DemuxerOptions.builder().keepEncryption(true).build())) {
            for (var track : demuxer.tracks()) {
                assertArrayEquals(new byte[16], demuxer.trackEncryption(track.id()).orElseThrow().defaultKeyId(),
                        "the tenc box names no key");
            }
            var packets = EncryptedFixtures.packets(demuxer);
            var used = new java.util.HashSet<Long>();
            for (var track : expected.tracks()) {
                var list = packets.get(track.id());
                assertEquals(periods.get(track.id()).size(), list.size(), "packets of track " + track.id());
                for (var index = 0; index < list.size(); index++) {
                    var period = periods.get(track.id()).get(index);
                    used.add(period);
                    assertArrayEquals(periodKey(track.id(), period).keyId(),
                            list.get(index).sideData().encryption().orElseThrow().keyId(),
                            "the key of sample " + index + " of track " + track.id());
                }
            }
            assertTrue(used.size() >= 3, "crypto periods " + used);
            var widevine = demuxer.protectionSystems().stream()
                    .filter(system -> system.systemId().equals(ProtectionSystem.WIDEVINE)).count();
            assertTrue(widevine >= 6, widevine + " Widevine headers, one per key");
            assertTrue(demuxer.protectionSystems().stream()
                    .anyMatch(system -> system.systemId().equals(ProtectionSystem.COMMON)), "the common pssh");
        }
        // ffmpeg reads no seig group and decrypts every sample with its one key: the samples of the first period
        // of the video track decrypt with that period's key, the others do not
        var tracks = expected.tracks();
        var video = trackOf(tracks, VideoTrack.class);
        var index = tracks.indexOf(tracks.stream().filter(VideoTrack.class::isInstance).findFirst().orElseThrow());
        var want = EncryptedFixtures.ffmpegPacketHashes(plain, null, List.of()).get(index);
        var got = EncryptedFixtures.ffmpegPacketHashes(encrypted, periodKey(video, 0).key(), List.of()).get(index);
        assertEquals(want.size(), got.size(), "ffmpeg's packets");
        var first = 0;
        for (var sample = 0; sample < want.size(); sample++) {
            if (periods.get(video).get(sample) == 0) {
                assertEquals(want.get(sample), got.get(sample), "ffmpeg's decryption of sample " + sample);
                first++;
            } else {
                assertFalse(want.get(sample).equals(got.get(sample)), "sample " + sample + " uses another key");
            }
        }
        assertTrue(first > 10, first + " samples in the first period");
    }

    /**
     * Decrypts a sample with {@code javax.crypto}: the protected bytes of its subsamples, joined, with AES-CTR from the
     * initialization vector in the high half of the counter block, or with AES-CBC over their whole blocks, the
     * chain running across the subsamples (ISO/IEC 23001-7 clauses 10.1 and 10.2, PIFF 1.1 clause 5.3.2).
     */
    private static byte[] jdkDecrypt(CommonEncryption.Scheme scheme, byte[] data, SampleEncryption encryption) {
        var ranges = new ArrayList<int[]>();
        if (encryption.subsamples().isEmpty()) {
            ranges.add(new int[]{0, data.length});
        } else {
            var position = 0;
            for (var subsample : encryption.subsamples()) {
                position += subsample.clearBytes();
                ranges.add(new int[]{position, (int) subsample.protectedBytes()});
                position += (int) subsample.protectedBytes();
            }
        }
        var joined = new ByteArrayOutputStream();
        for (var range : ranges) {
            joined.write(data, range[0], range[1]);
        }
        var protectedBytes = joined.toByteArray();
        try {
            var key = new SecretKeySpec(VIDEO_KEY, "AES");
            var iv = new IvParameterSpec(Arrays.copyOf(encryption.iv(), 16));
            byte[] plain;
            if (scheme == CommonEncryption.Scheme.CENC) {
                var cipher = Cipher.getInstance("AES/CTR/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, iv);
                plain = cipher.doFinal(protectedBytes);
            } else {
                var whole = protectedBytes.length / 16 * 16;
                var cipher = Cipher.getInstance("AES/CBC/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, iv);
                plain = protectedBytes.clone();
                System.arraycopy(cipher.doFinal(protectedBytes, 0, whole), 0, plain, 0, whole);
            }
            var result = data.clone();
            var position = 0;
            for (var range : ranges) {
                System.arraycopy(plain, position, result, range[0], range[1]);
                position += range[1];
            }
            return result;
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }
}

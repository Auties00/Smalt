package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.container.mp4.CommonEncryption;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the {@code ContentProtection} descriptors of DASH manifests: those of Axinom's multi-key stream must agree with
 * the protection its initialization segments declare (the default key identifier of the {@code tenc} box and the
 * {@code pssh} boxes of the {@code moov}), and a presentation over encrypted segments reports them per track, with
 * the protection of its segments, passed through encrypted or decrypted.
 */
@DisplayName("DASH content protection")
class DashContentProtectionTest {
    private static final String AXINOM = "axinom-MultiKey-Dash_h264_1080p_cenc-";

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"audio-en", "video-H264-288-400k", "video-H264-720-2100k"})
    @DisplayName("agree with the tenc and pssh boxes of Axinom's initialization segments")
    void axinom(String representation) throws IOException, MediaException.Malformed, MediaException,
            InterruptedException {
        var manifest = DashManifest.parse(Files.readString(Conformance.vector(AXINOM + "manifest.mpd"),
                StandardCharsets.UTF_8));
        var described = manifest.representations().stream()
                .filter(candidate -> candidate.parts().getFirst().uri().endsWith(representation + "_init.mp4"))
                .findFirst().orElseThrow();
        var descriptors = described.protections();
        assertEquals(3, descriptors.size(), "mp4protection, PlayReady and Widevine descriptors");
        var common = descriptors.stream()
                .filter(descriptor -> descriptor.schemeIdUri().equals(ContentProtection.MP4_PROTECTION))
                .findFirst().orElseThrow();
        assertEquals(Optional.of("cenc"), common.value());
        assertTrue(common.systemId().isEmpty());
        try (var source = MediaSource.of(Conformance.vector(AXINOM + representation + "_init.mp4"));
             var demuxer = new Mp4Demuxer(source, DemuxerOptions.builder().keepEncryption(true).build())) {
            var track = demuxer.tracks().getFirst();
            var encryption = demuxer.trackEncryption(track.id()).orElseThrow();
            assertArrayEquals(encryption.defaultKeyId(), common.defaultKeyId().orElseThrow(), "default_KID");
            for (var descriptor : descriptors) {
                if (descriptor == common) {
                    continue;
                }
                var system = descriptor.protectionSystem().orElseThrow();
                assertEquals(descriptor.systemId().orElseThrow(), system.systemId(), "the system of the cenc:pssh");
                assertTrue(demuxer.protectionSystems().contains(system), "the init segment holds the "
                        + system.systemId() + " header of the manifest");
            }
        }
    }

    @Test
    @DisplayName("reports the descriptors and the protection of each track, encrypted or decrypted")
    void presentation() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var keyId = HexFormat.of().parseHex("426d1a3278fd4f22873068db3974dda9");
        var key = HexFormat.of().parseHex("0123456789abcdef0123456789abcdef");
        var clear = Fixtures.testVideo("mp4", 160, 96, 1, List.of("-c:v", "libx264", "-bf", "0", "-an"));
        var sink = MediaSink.memory();
        try (var source = MediaSource.of(clear); var demuxer = new Mp4Demuxer(source);
             var muxer = new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.builder()
                     .encryption(CommonEncryption.forCbcs(keyId, key)).build())) {
            for (var element : demuxer.tracks()) {
                muxer.addTrack(element);
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        var widevine = ProtectionSystem.of(ProtectionSystem.WIDEVINE, List.of(keyId), new byte[]{8, 1});
        var manifest = """
                <?xml version="1.0"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" type="static" \
                mediaPresentationDuration="PT1S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011">
                  <Period>
                    <AdaptationSet mimeType="video/mp4">
                      <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cbcs" \
                cenc:default_KID="426d1a32-78fd-4f22-8730-68db3974dda9"/>
                      <ContentProtection schemeIdUri="urn:uuid:EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED">
                        <cenc:pssh>%s</cenc:pssh>
                      </ContentProtection>
                      <Representation id="v" bandwidth="100000">
                        <ContentProtection schemeIdUri="urn:example:own" value="x" cenc:default_KID="not a uuid"/>
                        <BaseURL>video.mp4</BaseURL>
                      </Representation>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """.formatted(Base64.getEncoder().encodeToString(widevine.toBox()));
        var files = java.util.Map.of("video.mp4", sink.toByteArray());
        DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                .map(MediaSource::of);
        var keep = DemuxerOptions.builder().dataReferences(resolver).keepEncryption(true).build();
        try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)), keep)) {
            var track = demuxer.tracks().getFirst().id();
            var descriptors = demuxer.contentProtection(track);
            assertEquals(3, descriptors.size());
            assertEquals(ContentProtection.of(ContentProtection.MP4_PROTECTION, "cbcs", keyId, null),
                    descriptors.getFirst());
            assertEquals(Optional.of(ProtectionSystem.WIDEVINE), descriptors.get(1).systemId());
            assertEquals(Optional.of(widevine), descriptors.get(1).protectionSystem());
            assertEquals(ContentProtection.of("urn:example:own", "x", null, null), descriptors.get(2));
            assertEquals(List.of(), demuxer.contentProtection(track + 1));
            var encryption = demuxer.trackEncryption(track).orElseThrow();
            assertEquals(CommonEncryption.Scheme.CBCS, encryption.scheme());
            assertArrayEquals(keyId, encryption.defaultKeyId());
            var encrypted = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                assertArrayEquals(keyId, packet.sideData().encryption().orElseThrow().keyId());
                encrypted.add(packet);
            }
            assertFalse(encrypted.isEmpty());
        }
        var decrypt = DemuxerOptions.builder().dataReferences(resolver).decryptionKeys(DecryptionKeys.of(keyId, key))
                .build();
        try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)), decrypt);
             var source = MediaSource.of(clear); var reference = new Mp4Demuxer(source)) {
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var expected = reference.read();
                assertArrayEquals(expected.data(), packet.data());
                assertTrue(packet.sideData().encryption().isEmpty());
            }
            assertEquals(null, reference.read());
        }
        var none = DemuxerOptions.builder().dataReferences(resolver).build();
        assertThrows(MediaException.MissingKey.class, () -> new DashDemuxer(MediaSource.of(
                manifest.getBytes(StandardCharsets.UTF_8)), none));
    }

    @Test
    @DisplayName("rejects a descriptor without a scheme and keeps a malformed pssh out")
    void malformed() throws MediaException.Malformed, MediaException.LimitExceeded, MediaException.Unsupported.Feature,
            InterruptedException {
        var text = """
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013"><Period><AdaptationSet>\
                <ContentProtection schemeIdUri="urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95">\
                <cenc:pssh>AAAA</cenc:pssh></ContentProtection>\
                <Representation id="a" mimeType="audio/mp4"><BaseURL>a.mp4</BaseURL></Representation>\
                </AdaptationSet></Period></MPD>""";
        var descriptor = DashManifest.parse(text).representations().getFirst().protections().getFirst();
        assertEquals(Optional.of(UUID.fromString("9a04f079-9840-4286-ab92-e65be0885f95")), descriptor.systemId());
        assertTrue(descriptor.protectionSystem().isEmpty());
        assertThrows(MediaException.Malformed.class, () -> DashManifest.parse(text.replace(
                "schemeIdUri=\"urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95\"", "")));
    }
}

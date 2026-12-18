package com.github.auties00.smalt.track;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.testkit.BuilderVariants;
import com.github.auties00.smalt.testkit.ValueContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Track values")
class TrackValuesTest {
    private static final byte[] KEY_ID = new byte[16];
    private static final byte[] IV = {1, 2, 3, 4, 5, 6, 7, 8};

    @Nested
    @DisplayName("VideoTrack")
    class Video {
        private static VideoTrack.Builder base() {
            return VideoTrack.builder().id(1).codec(Codec.H264).timeBase(new Rational(1, 90_000)).duration(900)
                    .codecConfig(new byte[]{1, 2}).language("fre").width(640).height(480)
                    .orientation(Orientation.NORMAL).frameRate(new Rational(30, 1)).color(ColorInfo.BT709_LIMITED)
                    .sampleAspectRatio(new Rational(1, 1)).interlacing(Interlacing.PROGRESSIVE)
                    .spherical(SphericalVideo.of(SphericalVideo.Equirectangular.FULL)).stereoMode(StereoMode.MONO)
                    .dolbyVision(DolbyVision.of(8, 4, 1)).crop(new VideoCrop(0, 8, 0, 0))
                    .stereoVideo(StereoVideo.stereo(StereoVideo.Eye.LEFT));
        }

        @Test
        @DisplayName("compares every property")
        void equality() throws Exception {
            var variants = new ArrayList<VideoTrack>(BuilderVariants.of(Video::base, VideoTrack.Builder::build, 4));
            variants.addAll(List.of(
                    base().codec(Codec.HEVC).build(),
                    base().timeBase(new Rational(1, 1000)).build(),
                    base().codecConfig(new byte[]{1, 3}).build(),
                    base().language("eng").build(),
                    base().languageTag("fr-CA").build(),
                    base().frameRate(new Rational(25, 1)).build(),
                    base().color(ColorInfo.BT601_LIMITED).build(),
                    base().noSampleAspectRatio().build(),
                    base().noInterlacing().build(),
                    base().noSpherical().build(),
                    base().noStereoMode().build(),
                    base().noDolbyVision().build(),
                    base().noCrop().build(),
                    base().noStereoVideo().build()));
            ValueContract.check(() -> base().build(), variants);
        }

        @Test
        @DisplayName("removes the optional descriptions through the reset setters")
        void resets() {
            var track = base().noSpherical().noStereoMode().noCrop().noStereoVideo().build();
            assertEquals(Optional.empty(), track.spherical());
            assertEquals(Optional.empty(), track.stereoMode());
            assertEquals(Optional.empty(), track.crop());
            assertEquals(Optional.empty(), track.stereoVideo());
            assertEquals(base().build(), track.toBuilder().spherical(SphericalVideo.of(
                            SphericalVideo.Equirectangular.FULL)).stereoMode(StereoMode.MONO)
                    .crop(new VideoCrop(0, 8, 0, 0)).stereoVideo(StereoVideo.stereo(StereoVideo.Eye.LEFT)).build());
        }

        @Test
        @DisplayName("derives the language tag from the ISO 639-2 code unless one is given")
        void languageTag() {
            assertEquals(Optional.of("fr"), base().build().languageTag());
            assertEquals(Optional.of("fr-CA"), base().languageTag("fr-CA").build().languageTag());
            assertEquals(Optional.empty(), base().language(null).build().languageTag());
        }

        @Test
        @DisplayName("rejects a missing codec or time base, a codec of another kind, a negative size and a crop that "
                + "leaves nothing")
        void validates() {
            assertThrows(NullPointerException.class, () -> VideoTrack.builder().timeBase(new Rational(1, 1)).build());
            assertThrows(NullPointerException.class, () -> VideoTrack.builder().codec(Codec.H264).build());
            assertThrows(IllegalArgumentException.class, () -> base().codec(Codec.AAC).build());
            assertThrows(IllegalArgumentException.class, () -> base().width(-1).build());
            assertThrows(IllegalArgumentException.class, () -> base().height(-1).build());
            assertThrows(IllegalArgumentException.class, () -> base().crop(new VideoCrop(240, 240, 0, 0)).build());
            assertThrows(IllegalArgumentException.class, () -> base().crop(new VideoCrop(0, 0, 320, 320)).build());
            // an undeclared size cannot be checked against the crop
            assertEquals(new VideoCrop(240, 240, 0, 0),
                    base().width(0).height(0).crop(new VideoCrop(240, 240, 0, 0)).build().crop().orElseThrow());
        }
    }

    @Nested
    @DisplayName("AudioTrack")
    class Audio {
        private static AudioTrack.Builder base() {
            return AudioTrack.builder().id(2).codec(Codec.AAC).timeBase(new Rational(1, 48_000)).duration(48_000)
                    .codecConfig(new byte[]{0x11, (byte) 0x90}).language("eng").sampleRate(48_000)
                    .layout(ChannelLayout.STEREO).bitsPerSample(16).skipSamples(1024);
        }

        @Test
        @DisplayName("compares every property")
        void equality() throws Exception {
            var variants = new ArrayList<AudioTrack>(BuilderVariants.of(Audio::base, AudioTrack.Builder::build, 4));
            variants.addAll(List.of(
                    base().codec(Codec.OPUS).build(),
                    base().timeBase(new Rational(1, 1000)).build(),
                    base().codecConfig(new byte[]{0x12, 0x10}).build(),
                    base().language("fre").build(),
                    base().languageTag("en-GB").build(),
                    base().layout(ChannelLayout.MONO).build()));
            ValueContract.check(() -> base().build(), variants);
        }

        @Test
        @DisplayName("rejects a missing codec or time base, a codec of another kind and negative numbers")
        void validates() {
            assertThrows(NullPointerException.class, () -> AudioTrack.builder().timeBase(new Rational(1, 1)).build());
            assertThrows(NullPointerException.class, () -> AudioTrack.builder().codec(Codec.AAC).build());
            assertThrows(IllegalArgumentException.class, () -> base().codec(Codec.H264).build());
            assertThrows(IllegalArgumentException.class, () -> base().sampleRate(-1).build());
            assertThrows(IllegalArgumentException.class, () -> base().bitsPerSample(-1).build());
            assertThrows(IllegalArgumentException.class, () -> base().skipSamples(-1).build());
        }
    }

    @Nested
    @DisplayName("DataTrack")
    class Data {
        private static DataTrack.Builder base() {
            return DataTrack.builder().id(3).codec(Codec.MOV_TEXT).timeBase(new Rational(1, 1000)).duration(5000)
                    .codecConfig(new byte[]{9}).language("ita").handler("sbtl").format("tx3g").size(640, 60);
        }

        @Test
        @DisplayName("compares every property")
        void equality() throws Exception {
            var variants = new ArrayList<DataTrack>(BuilderVariants.of(Data::base, DataTrack.Builder::build, 2));
            variants.addAll(List.of(
                    base().codec(Codec.WEBVTT).build(),
                    base().timeBase(new Rational(1, 90_000)).build(),
                    base().codecConfig(new byte[]{8}).build(),
                    base().language("eng").build(),
                    base().languageTag("it-CH").build(),
                    base().handler("text").build(),
                    base().format("wvtt").build(),
                    base().size(641, 60).build(),
                    base().size(640, 61).build(),
                    base().noSize().build()));
            ValueContract.check(() -> base().build(), variants);
        }

        @Test
        @DisplayName("keeps a size from 1 to 65535 on each side and removes it on request")
        void size() {
            var track = base().size(0xFFFF, 1).build();
            assertEquals(0xFFFF, track.width());
            assertEquals(1, track.height());
            var none = track.toBuilder().noSize().build();
            assertEquals(0, none.width());
            assertEquals(0, none.height());
            assertThrows(IllegalArgumentException.class, () -> base().size(0, 60));
            assertThrows(IllegalArgumentException.class, () -> base().size(640, 0));
            assertThrows(IllegalArgumentException.class, () -> base().size(0x10000, 60));
            assertThrows(IllegalArgumentException.class, () -> base().size(640, 0x10000));
        }

        @Test
        @DisplayName("derives the language tag from the ISO 639-2 code unless one is given")
        void languageTag() {
            assertEquals(Optional.of("it"), base().build().languageTag());
            assertEquals(Optional.of("it-CH"), base().languageTag("it-CH").build().languageTag());
        }
    }

    @Nested
    @DisplayName("PacketSideData")
    class SideData {
        private static PacketSideData.Builder base() {
            return PacketSideData.builder().discard(10, 20).newCodecConfig(new byte[]{1})
                    .newTrack(AudioTrack.builder().codec(Codec.OPUS).timeBase(new Rational(1, 48_000)).build())
                    .hdr10Plus(new byte[]{2}).alphaFrame(new byte[]{3}).encryption(encryption("cenc", 0, 0))
                    .extra("key", new byte[]{4});
        }

        @Test
        @DisplayName("compares every field, the extra entries by content")
        void equality() throws Exception {
            ValueContract.check(() -> base().build(), List.of(
                    base().discard(11, 20).build(),
                    base().discard(10, 21).build(),
                    base().newCodecConfig(new byte[]{5}).build(),
                    base().newTrack(null).build(),
                    base().hdr10Plus(new byte[]{5}).build(),
                    base().alphaFrame(new byte[]{5}).build(),
                    base().encryption(encryption("cbcs", 1, 9)).build(),
                    base().extra("key", new byte[]{5}).build(),
                    base().extra("other", new byte[]{4}).build()));
        }

        @Test
        @DisplayName("is empty only without any field")
        void empty() {
            assertTrue(PacketSideData.NONE.isEmpty());
            assertTrue(PacketSideData.builder().build().isEmpty());
            assertFalse(PacketSideData.builder().discard(0, 1).build().isEmpty());
            assertFalse(PacketSideData.builder().newCodecConfig(new byte[0]).build().isEmpty());
            assertFalse(PacketSideData.builder().hdr10Plus(new byte[0]).build().isEmpty());
            assertFalse(PacketSideData.builder().alphaFrame(new byte[0]).build().isEmpty());
            assertFalse(PacketSideData.builder().encryption(encryption("cenc", 0, 0)).build().isEmpty());
            assertFalse(PacketSideData.builder().extra("a", new byte[0]).build().isEmpty());
        }

        @Test
        @DisplayName("names the sizes of its payloads in its text form")
        void text() {
            var text = base().build().toString();
            for (var part : List.of("discardStart=10", "discardEnd=20", "newCodecConfig=1 bytes", "hdr10Plus=1 bytes",
                    "alphaFrame=1 bytes", "scheme=cenc", "key=1 bytes", "newTrack=")) {
                assertTrue(text.contains(part), part + " in " + text);
            }
            assertEquals("PacketSideData[discardStart=0, discardEnd=0]", PacketSideData.NONE.toString());
        }

        @Test
        @DisplayName("rejects a negative discard")
        void discard() {
            assertThrows(IllegalArgumentException.class, () -> PacketSideData.builder().discard(-1, 0));
            assertThrows(IllegalArgumentException.class, () -> PacketSideData.builder().discard(0, -1));
            assertEquals(Map.of(), PacketSideData.builder().discard(0, 0).build().extra());
        }
    }

    @Nested
    @DisplayName("SampleEncryption")
    class Encryption {
        @Test
        @DisplayName("compares scheme, pattern, key, vector, constancy and subsamples")
        void equality() throws Exception {
            var subsamples = List.of(new SampleEncryption.Subsample(16, 64));
            ValueContract.check(() -> SampleEncryption.of("cbcs", 1, 9, KEY_ID, IV, false, subsamples), List.of(
                    SampleEncryption.of("cens", 1, 9, KEY_ID, IV, false, subsamples),
                    SampleEncryption.of("cbcs", 2, 9, KEY_ID, IV, false, subsamples),
                    SampleEncryption.of("cbcs", 1, 8, KEY_ID, IV, false, subsamples),
                    SampleEncryption.of("cbcs", 1, 9, new byte[16], new byte[16], false, subsamples),
                    SampleEncryption.of("cbcs", 1, 9, otherKey(), IV, false, subsamples),
                    SampleEncryption.of("cbcs", 1, 9, KEY_ID, IV, true, subsamples),
                    SampleEncryption.of("cbcs", 1, 9, KEY_ID, IV, false, List.of())));
        }

        @Test
        @DisplayName("copies the key and vector it is given and returns copies")
        void copies() {
            var key = otherKey();
            var encryption = SampleEncryption.of("cenc", 0, 0, key, IV, false, List.of());
            key[0] = 0;
            assertEquals(7, encryption.keyId()[0]);
            encryption.keyId()[0] = 0;
            encryption.iv()[0] = 0;
            assertEquals(7, encryption.keyId()[0]);
            assertArrayEquals(IV, encryption.iv());
            assertTrue(SampleEncryption.of("cenc", 0, 0, KEY_ID, IV, true, List.of()).toString()
                    .contains("(constant)"));
            assertFalse(encryption.toString().contains("(constant)"));
        }

        @Test
        @DisplayName("rejects a scheme that is not four printable characters, a pattern outside 0 to 15 and keys or "
                + "vectors of other lengths")
        void validates() {
            assertThrows(IllegalArgumentException.class, () -> encryption("cen", 0, 0));
            assertThrows(IllegalArgumentException.class, () -> encryption("cen\u0001", 0, 0));
            assertThrows(IllegalArgumentException.class, () -> encryption("cen\u007F", 0, 0));
            assertThrows(IllegalArgumentException.class, () -> encryption("cenc", -1, 0));
            assertThrows(IllegalArgumentException.class, () -> encryption("cenc", 16, 0));
            assertThrows(IllegalArgumentException.class, () -> encryption("cenc", 0, -1));
            assertThrows(IllegalArgumentException.class, () -> encryption("cenc", 0, 16));
            assertThrows(IllegalArgumentException.class,
                    () -> SampleEncryption.of("cenc", 0, 0, new byte[15], IV, false, List.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> SampleEncryption.of("cenc", 0, 0, KEY_ID, new byte[12], false, List.of()));
            assertThrows(NullPointerException.class,
                    () -> SampleEncryption.of(null, 0, 0, KEY_ID, IV, false, List.of()));
        }

        @Test
        @DisplayName("bounds a subsample to 16 clear and 32 protected bits")
        void subsamples() {
            assertEquals(0xFFFF, new SampleEncryption.Subsample(0xFFFF, 0xFFFFFFFFL).clearBytes());
            assertThrows(IllegalArgumentException.class, () -> new SampleEncryption.Subsample(-1, 0));
            assertThrows(IllegalArgumentException.class, () -> new SampleEncryption.Subsample(0x10000, 0));
            assertThrows(IllegalArgumentException.class, () -> new SampleEncryption.Subsample(0, -1));
            assertThrows(IllegalArgumentException.class, () -> new SampleEncryption.Subsample(0, 0x100000000L));
        }
    }

    @Nested
    @DisplayName("Video descriptions")
    class Descriptions {
        @Test
        @DisplayName("SphericalVideo bounds the pose and refuses a NUL in the source")
        void spherical() {
            var full = SphericalVideo.Equirectangular.FULL;
            assertEquals(180.0, new SphericalVideo(full, 180, 90, -180, "a").yaw());
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, 180.5, 0, 0, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, -180.5, 0, 0, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, 0, 90.5, 0, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, 0, -90.5, 0, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, 0, 0, 181, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, 0, 0, -181, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, Double.NaN, 0, 0, ""));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo(full, 0, 0, 0, "a\0b"));
            assertThrows(NullPointerException.class, () -> new SphericalVideo(null, 0, 0, 0, ""));
            assertThrows(NullPointerException.class, () -> new SphericalVideo(full, 0, 0, 0, null));
        }

        @Test
        @DisplayName("projections keep their fields to 32 unsigned bits, and a mesh compares its bytes")
        void projections() throws Exception {
            assertEquals(0xFFFFFFFFL, new SphericalVideo.Equirectangular(0, 0, 0, 0xFFFFFFFFL).right());
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo.Equirectangular(-1, 0, 0, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> new SphericalVideo.Equirectangular(0, 0x100000000L, 0, 0));
            assertEquals(0xFFFFFFFFL, new SphericalVideo.Cubemap(0xFFFFFFFFL, 0).layout());
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo.Cubemap(0, -1));
            assertThrows(IllegalArgumentException.class, () -> new SphericalVideo.Cubemap(0x100000000L, 0));
            var data = new byte[]{1, 2, 3};
            var mesh = SphericalVideo.Mesh.of(data);
            data[0] = 9;
            assertEquals(1, mesh.data()[0]);
            ValueContract.check(() -> SphericalVideo.Mesh.of(new byte[]{1, 2, 3}),
                    List.of(SphericalVideo.Mesh.of(new byte[]{1, 2}), SphericalVideo.Mesh.of(new byte[]{1, 2, 4})));
        }

        @Test
        @DisplayName("VideoCrop refuses negative amounts and fits only a picture it leaves a pixel of")
        void crop() {
            assertThrows(IllegalArgumentException.class, () -> new VideoCrop(-1, 0, 0, 0));
            assertThrows(IllegalArgumentException.class, () -> new VideoCrop(0, -1, 0, 0));
            assertThrows(IllegalArgumentException.class, () -> new VideoCrop(0, 0, -1, 0));
            assertThrows(IllegalArgumentException.class, () -> new VideoCrop(0, 0, 0, -1));
            assertTrue(new VideoCrop(0, 0, 0, 0).isEmpty());
            for (var crop : List.of(new VideoCrop(1, 0, 0, 0), new VideoCrop(0, 1, 0, 0), new VideoCrop(0, 0, 1, 0),
                    new VideoCrop(0, 0, 0, 1))) {
                assertFalse(crop.isEmpty(), crop.toString());
            }
            assertTrue(new VideoCrop(1, 1, 1, 1).fits(3, 3));
            assertFalse(new VideoCrop(1, 1, 1, 2).fits(3, 3));
            assertFalse(new VideoCrop(1, 2, 1, 1).fits(3, 3));
            assertFalse(new VideoCrop(0, 0, Integer.MAX_VALUE, Integer.MAX_VALUE).fits(Integer.MAX_VALUE, 1));
        }

        @Test
        @DisplayName("StereoVideo bounds the baseline, field of view and disparity adjustment")
        void stereo() {
            var eye = StereoVideo.Eye.RIGHT;
            assertEquals(new StereoVideo(true, true, false, false, eye, 0, 0, 0), StereoVideo.stereo(eye));
            assertEquals(10000, new StereoVideo(true, true, false, false, eye, 0xFFFFFFFFL, 10000, 0xFFFFFFFFL)
                    .disparityAdjustment());
            assertThrows(NullPointerException.class, () -> new StereoVideo(true, true, false, false, null, 0, 0, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> new StereoVideo(true, true, false, false, eye, -1, 0, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> new StereoVideo(true, true, false, false, eye, 0x100000000L, 0, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> new StereoVideo(true, true, false, false, eye, 0, 0, -1));
            assertThrows(IllegalArgumentException.class,
                    () -> new StereoVideo(true, true, false, false, eye, 0, 0, 0x100000000L));
            assertThrows(IllegalArgumentException.class,
                    () -> new StereoVideo(true, true, false, false, eye, 0, 10001, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> new StereoVideo(true, true, false, false, eye, 0, -10001, 0));
        }
    }

    private static SampleEncryption encryption(String scheme, int crypt, int skip) {
        return SampleEncryption.of(scheme, crypt, skip, KEY_ID, IV, false, List.of());
    }

    private static byte[] otherKey() {
        var key = new byte[16];
        key[0] = 7;
        return key;
    }
}

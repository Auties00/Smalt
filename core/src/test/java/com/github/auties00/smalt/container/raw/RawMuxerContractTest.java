package com.github.auties00.smalt.container.raw;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.testkit.ValueContract;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The calling contract of the raw stream muxer (MP3, FLAC and AMR files): what a caller may declare, tag, write
 * and configure, and when; a caller's mistake is an {@link IllegalArgumentException} or
 * {@link IllegalStateException}, a damaged configuration {@link MediaException.Malformed}, and a mistaken call
 * changes nothing written.
 */
@DisplayName("raw stream muxer contract")
final class RawMuxerContractTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    /**
     * The track and the first packets of a sample.
     */
    private record Stream(Track track, List<Packet> packets) {
        private static Stream of(String sample) throws Exception {
            try (var source = MediaSource.of(SAMPLES.resolve(sample)); var demuxer = Containers.openDemuxer(source)) {
                var packets = new ArrayList<Packet>();
                for (var packet = demuxer.read(); packet != null && packets.size() < 6; packet = demuxer.read()) {
                    packets.add(packet);
                }
                return new Stream(demuxer.tracks().getFirst(), packets);
            }
        }
    }

    private static AudioTrack audio(int id, Codec codec, ChannelLayout layout, byte[] config) {
        var builder = AudioTrack.builder().id(id).codec(codec).timeBase(Rational.timeBaseOf(8000)).sampleRate(8000)
                .layout(layout);
        if (config != null) {
            builder.codecConfig(config);
        }
        return builder.build();
    }

    private static byte[] write(Stream stream, RawMuxerOptions options, MediaTags tags) throws Exception {
        var memory = MediaSink.memory();
        try (var muxer = new RawMuxer(memory, options)) {
            muxer.addTrack(stream.track());
            if (tags != null) {
                muxer.setTags(tags);
            }
            for (var packet : stream.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return memory.toByteArray();
    }

    private static boolean contains(byte[] data, String text) {
        var needle = text.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (var at = 0; at + needle.length <= data.length; at++) {
            for (var i = 0; i < needle.length; i++) {
                if (data[at + i] != needle[i]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    @Nested
    @DisplayName("declaring the track")
    final class Declaring {
        @Test
        @DisplayName("refuses a codec without a raw form, a second track and a track after the first packet")
        void refused() throws Exception {
            var mp3 = Stream.of("mp3/vbr-xing.mp3");
            try (var muxer = new RawMuxer(MediaSink.memory())) {
                assertThrows(IllegalArgumentException.class,
                        () -> muxer.addTrack(audio(1, Codec.OPUS, ChannelLayout.STEREO, null)));
                muxer.addTrack(mp3.track());
                assertThrows(IllegalStateException.class, () -> muxer.addTrack(mp3.track()));
                muxer.writePacket(mp3.packets().getFirst());
                assertThrows(IllegalStateException.class,
                        () -> muxer.addTrack(audio(2, Codec.AMR_NB, ChannelLayout.MONO, null)));
            }
            try (var muxer = new RawMuxer(MediaSink.memory())) {
                assertThrows(IllegalStateException.class, () -> muxer.writePacket(mp3.packets().getFirst()),
                        "a packet before the track");
            }
        }

        @Test
        @DisplayName("refuses an AMR track of more channels than an AMR file holds")
        void amrChannels() throws Exception {
            try (var muxer = new RawMuxer(MediaSink.memory())) {
                var sixteen = ChannelLayout.defaultFor(16);
                assertThrows(IllegalArgumentException.class,
                        () -> muxer.addTrack(audio(1, Codec.AMR_WB, sixteen, null)));
                muxer.addTrack(audio(1, Codec.AMR_WB, ChannelLayout.defaultFor(15), null));
            }
        }

        @Test
        @DisplayName("refuses a FLAC track without its configuration, and one whose configuration is damaged")
        void flacConfig() throws Exception {
            var flac = Stream.of("flac/flac.flac");
            var config = flac.track().codecConfig().orElseThrow();
            try (var muxer = new RawMuxer(MediaSink.memory())) {
                assertThrows(IllegalArgumentException.class,
                        () -> muxer.addTrack(audio(1, Codec.FLAC, ChannelLayout.STEREO, null)));
                var marker = config.clone();
                marker[1] = 'X';
                assertThrows(MediaException.Malformed.class,
                        () -> muxer.addTrack(audio(1, Codec.FLAC, ChannelLayout.STEREO, marker)));
                var shortInfo = config.clone();
                shortInfo[7] = 33;
                assertThrows(MediaException.Malformed.class,
                        () -> muxer.addTrack(audio(1, Codec.FLAC, ChannelLayout.STEREO, shortInfo)));
                // a second block that claims more bytes than follow
                var truncated = Arrays.copyOf(config, 42 + 4 + 10);
                truncated[4] &= 0x7F;
                truncated[42] = 4;
                truncated[45] = 100;
                assertThrows(MediaException.Malformed.class,
                        () -> muxer.addTrack(audio(1, Codec.FLAC, ChannelLayout.STEREO, truncated)));
                assertThrows(MediaException.Malformed.class,
                        () -> muxer.addTrack(audio(1, Codec.FLAC, ChannelLayout.STEREO, new byte[10])));
            }
        }
    }

    @Nested
    @DisplayName("tags")
    final class Tags {
        private static final MediaTags TITLE = MediaTags.builder().set(StandardTag.TITLE, "a title").build();

        @Test
        @DisplayName("need a declared track and come before the first packet")
        void order() throws Exception {
            var mp3 = Stream.of("mp3/vbr-xing.mp3");
            try (var muxer = new RawMuxer(MediaSink.memory())) {
                assertFalse(muxer.supportsTags());
                assertThrows(MediaException.Unsupported.class, () -> muxer.setTags(TITLE));
                muxer.addTrack(mp3.track());
                assertTrue(muxer.supportsTags());
                muxer.writePacket(mp3.packets().getFirst());
                assertThrows(IllegalStateException.class, () -> muxer.setTags(TITLE));
            }
        }

        @Test
        @DisplayName("go into an ID3v2 tag ahead of MP3 frames, and none when the tags are empty")
        void mp3() throws Exception {
            var mp3 = Stream.of("mp3/vbr-xing.mp3");
            var tagged = write(mp3, RawMuxerOptions.defaults(), TITLE);
            assertTrue(contains(Arrays.copyOf(tagged, 3), "ID3"));
            assertTrue(contains(tagged, "a title"));
            var empty = write(mp3, RawMuxerOptions.defaults(), MediaTags.builder().build());
            assertFalse(contains(Arrays.copyOf(empty, 3), "ID3"));
            assertArrayEquals(write(mp3, RawMuxerOptions.defaults(), null), empty);
        }

        @Test
        @DisplayName("go into the Vorbis comment block of a FLAC file")
        void flac() throws Exception {
            var flac = Stream.of("flac/flac.flac");
            var tagged = write(flac, RawMuxerOptions.defaults(), TITLE);
            assertTrue(contains(Arrays.copyOf(tagged, 4), "fLaC"));
            assertTrue(contains(tagged, "a title"));
        }
    }

    @Nested
    @DisplayName("packets and the finish")
    final class Packets {
        @Test
        @DisplayName("refuse a packet of another track, a packet or a finish after the finish, and a finish with no"
                + " track")
        void order() throws Exception {
            var amr = Stream.of("amr/nb.amr");
            var memory = MediaSink.memory();
            try (var muxer = new RawMuxer(memory)) {
                assertThrows(IllegalStateException.class, muxer::finish);
                muxer.addTrack(amr.track());
                var stray = amr.packets().getFirst();
                assertThrows(IllegalArgumentException.class, () -> muxer.writePacket(new Packet(stray.trackId() + 1,
                        stray.data(), stray.pts(), stray.dts(), stray.duration(), true)));
                assertEquals(0, memory.size(), "a refused packet writes nothing");
                for (var packet : amr.packets()) {
                    muxer.writePacket(packet);
                }
                muxer.finish();
                assertThrows(IllegalStateException.class, () -> muxer.writePacket(stray));
                assertThrows(IllegalStateException.class, muxer::finish);
            }
            assertTrue(contains(Arrays.copyOf(memory.toByteArray(), 6), "#!AMR\n"));
        }

        @Test
        @DisplayName("of a stream that got no packet write its header alone")
        void empty() throws Exception {
            for (var sample : List.of("flac/flac.flac", "amr/nb.amr")) {
                var stream = Stream.of(sample);
                var written = write(new Stream(stream.track(), List.of()), RawMuxerOptions.defaults(), null);
                var full = write(stream, RawMuxerOptions.defaults(), null);
                var magic = sample.startsWith("flac") ? "fLaC" : "#!AMR";
                assertTrue(contains(Arrays.copyOf(written, magic.length()), magic), sample);
                var frames = 0;
                for (var packet : stream.packets()) {
                    frames += packet.data().length;
                }
                assertEquals(full.length - frames, written.length, sample + ": the header of the full file");
            }
        }

        @Test
        @DisplayName("of MP3 reserve a Xing frame on a seekable sink unless the options turn it off")
        void xing() throws Exception {
            var mp3 = Stream.of("mp3/vbr-xing.mp3");
            var off = RawMuxerOptions.builder().xingTag(false).build();
            var plain = write(mp3, off, null);
            var frames = 0;
            for (var packet : mp3.packets()) {
                frames += packet.data().length;
            }
            assertEquals(frames, plain.length, "the frames alone");
            assertTrue(write(mp3, RawMuxerOptions.defaults(), null).length > plain.length, "one more frame");
            ValueContract.check(RawMuxerOptions::defaults, List.of(off));
        }
    }

    @Nested
    @DisplayName("configuration updates")
    final class Configuration {
        @Test
        @DisplayName("refuse an undeclared track and a finished muxer, and are ignored for a codec other than FLAC")
        void refused() throws Exception {
            var amr = Stream.of("amr/nb.amr");
            var memory = MediaSink.memory();
            try (var muxer = new RawMuxer(memory)) {
                assertThrows(IllegalArgumentException.class, () -> muxer.updateCodecConfig(1, new byte[1]));
                muxer.addTrack(amr.track());
                assertThrows(IllegalArgumentException.class,
                        () -> muxer.updateCodecConfig(amr.track().id() + 1, new byte[1]));
                muxer.updateCodecConfig(amr.track().id(), new byte[]{1, 2, 3});
                for (var packet : amr.packets()) {
                    muxer.writePacket(packet);
                }
                muxer.finish();
                assertThrows(IllegalStateException.class, () -> muxer.updateCodecConfig(amr.track().id(), new byte[1]));
            }
            assertArrayEquals(write(amr, RawMuxerOptions.defaults(), null), memory.toByteArray());
        }

        @Test
        @DisplayName("of FLAC replace the header before the first packet and rewrite it in place after, on a sink"
                + " that seeks")
        void flac() throws Exception {
            var flac = Stream.of("flac/flac.flac");
            var config = flac.track().codecConfig().orElseThrow();
            var changed = config.clone();
            // the minimum block size of STREAMINFO, which the finish leaves as given
            changed[8] = 0;
            changed[9] = 16;
            for (var early : new boolean[]{true, false}) {
                var memory = MediaSink.memory();
                try (var muxer = new RawMuxer(memory)) {
                    muxer.addTrack(flac.track());
                    if (early) {
                        muxer.updateCodecConfig(flac.track().id(), changed);
                    }
                    for (var packet : flac.packets()) {
                        muxer.writePacket(packet);
                    }
                    if (!early) {
                        muxer.updateCodecConfig(flac.track().id(), changed);
                    }
                    var damaged = changed.clone();
                    damaged[0] = 0;
                    assertThrows(MediaException.Malformed.class,
                            () -> muxer.updateCodecConfig(flac.track().id(), damaged));
                    muxer.finish();
                }
                assertBlockSize(memory, early);
            }
        }

        private static void assertBlockSize(ByteArrayMediaSink memory, boolean early) {
            var written = memory.toByteArray();
            assertEquals(0, written[8], early ? "before the first packet" : "in place");
            assertEquals(16, written[9], early ? "before the first packet" : "in place");
        }
    }
}

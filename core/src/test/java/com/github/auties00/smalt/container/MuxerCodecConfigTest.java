package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.NalConfigs;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A codec configuration a muxer reads to write it comes from input the caller cannot check (a demuxer, a file), so
 * a corrupt one is {@link MediaException.Malformed} and one the muxer cannot carry
 * {@link MediaException.Unsupported}, never the caller's {@link IllegalArgumentException}; only a missing
 * configuration is the caller's error.
 */
@DisplayName("codec configurations a muxer reads")
class MuxerCodecConfigTest {
    private static VideoTrack rawVideo(byte[] config) {
        return VideoTrack.builder().id(1).codec(Codec.RAW_VIDEO).timeBase(new Rational(1, 25)).width(4).height(4)
                .codecConfig(config).build();
    }

    private static byte[] unknownVersion() {
        var config = RawVideoFormat.of(RawPixelFormat.YUV420P).toCodecConfig();
        config[4] = 99;
        return config;
    }

    private static AudioTrack audio(Codec codec, int channels, byte[] config) {
        return AudioTrack.builder().id(1).codec(codec).timeBase(Rational.timeBaseOf(48_000)).sampleRate(48_000)
                .layout(ChannelLayout.defaultFor(channels))
                .codecConfig(config).build();
    }

    /** An {@code OpusHead} of channel mapping family 255 with three uncoupled streams. */
    private static byte[] opusHeadFamily255() {
        var head = new byte[19 + 2 + 3];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        head[8] = 1;
        head[9] = 3;
        head[12] = (byte) 0x80;
        head[13] = (byte) 0xBB;
        head[18] = (byte) 255;
        head[19] = 3;
        head[20] = 0;
        head[21] = 0;
        head[22] = 1;
        head[23] = 2;
        return head;
    }

    @Nested
    @DisplayName("uncompressed video")
    class RawVideo {
        @Test
        @DisplayName("MP4: a corrupt configuration is Malformed, an unknown layout version Unsupported")
        void mp4() throws IOException {
            var options = Mp4MuxerOptions.quickTime();
            assertThrows(MediaException.Malformed.class,
                    () -> new Mp4Muxer(MediaSink.memory(), options).addTrack(rawVideo(new byte[]{1, 2, 3})));
            assertThrows(MediaException.Unsupported.class,
                    () -> new Mp4Muxer(MediaSink.memory(), options).addTrack(rawVideo(unknownVersion())));
            assertThrows(IllegalArgumentException.class,
                    () -> new Mp4Muxer(MediaSink.memory(), options).addTrack(rawVideo(null)), "no configuration");
        }

        @Test
        @DisplayName("Matroska: a corrupt configuration is Malformed, an unknown layout version Unsupported")
        void matroska() {
            assertThrows(MediaException.Malformed.class,
                    () -> new MatroskaMuxer(MediaSink.memory()).addTrack(rawVideo(new byte[]{1, 2, 3})));
            assertThrows(MediaException.Unsupported.class,
                    () -> new MatroskaMuxer(MediaSink.memory()).addTrack(rawVideo(unknownVersion())));
        }

        @Test
        @DisplayName("the configuration parser reports only Malformed and Unsupported")
        void parser() {
            assertThrows(MediaException.Malformed.class, () -> RawVideoFormat.fromCodecConfig(new byte[3]));
            assertThrows(MediaException.Unsupported.class, () -> RawVideoFormat.fromCodecConfig(unknownVersion()));
        }
    }

    @Nested
    @DisplayName("Xiph audio")
    class Xiph {
        @Test
        @DisplayName("Matroska: an OpusHead or Vorbis headers that do not parse are Malformed")
        void matroska() {
            assertThrows(MediaException.Malformed.class,
                    () -> new MatroskaMuxer(MediaSink.memory()).addTrack(audio(Codec.OPUS, 2, new byte[10])));
            var vorbis = audio(Codec.VORBIS, 2, new byte[]{1, 1, 0, 0});
            assertThrows(MediaException.Malformed.class, () -> new MatroskaMuxer(MediaSink.memory()).addTrack(vorbis));
        }

        @Test
        @DisplayName("Ogg: an OpusHead that does not parse is Malformed")
        void ogg() {
            var head = new byte[19];
            System.arraycopy("OpusTail".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
            head[8] = 1;
            head[9] = 2;
            assertThrows(MediaException.Malformed.class,
                    () -> new OggMuxer(MediaSink.memory()).addTrack(audio(Codec.OPUS, 2, head)));
        }
    }

    @Nested
    @DisplayName("MPEG-TS")
    class Ts {
        @Test
        @DisplayName("a configuration that does not parse is Malformed when the track is declared")
        void atDeclaration() {
            var av1 = VideoTrack.builder().id(1).codec(Codec.AV1).timeBase(Rational.timeBaseOf(90_000)).width(64)
                    .height(48).codecConfig(new byte[4]).build();
            assertThrows(MediaException.Malformed.class, () -> new TsMuxer(MediaSink.memory()).addTrack(av1));
            var avc = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(Rational.timeBaseOf(90_000)).width(64)
                    .height(48).codecConfig(new byte[]{1, 2, 3}).build();
            assertThrows(MediaException.Malformed.class, () -> new TsMuxer(MediaSink.memory()).addTrack(avc));
            var missing = avc.toBuilder().codecConfig(null).build();
            assertThrows(IllegalArgumentException.class, () -> new TsMuxer(MediaSink.memory()).addTrack(missing));
        }

        @Test
        @DisplayName("an Opus channel mapping without a transport stream code is Unsupported")
        void opusMapping() {
            assertThrows(MediaException.Unsupported.class,
                    () -> new TsMuxer(MediaSink.memory()).addTrack(audio(Codec.OPUS, 3, opusHeadFamily255())));
        }

        @Test
        @DisplayName("a new configuration in a packet that does not parse is Malformed")
        void inPacket() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, InterruptedException {
            var config = NalConfigs.avcConfig(List.of(new byte[]{0x67, 0x42, 0x00, 0x1E, (byte) 0x80}),
                    List.of(new byte[]{0x68, (byte) 0xCE}));
            var track = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(Rational.timeBaseOf(90_000)).width(64)
                    .height(48).codecConfig(config).build();
            var muxer = new TsMuxer(MediaSink.memory());
            muxer.addTrack(track);
            var side = PacketSideData.builder().newCodecConfig(new byte[]{1, 2, 3}).build();
            var packet = new Packet(1, new byte[]{0, 0, 0, 3, 0x65, (byte) 0xB8, 1}, 0, 0, 3000, Set.of(PacketFlag.KEY),
                    side);
            assertThrows(MediaException.Malformed.class, () -> muxer.writePacket(packet));
            var aac = audio(Codec.AAC, 2, new byte[]{0x12, 0x10});
            var aacMuxer = new TsMuxer(MediaSink.memory());
            aacMuxer.addTrack(aac);
            var truncated = new Packet(1, new byte[8], 0, 0, 1024, Set.of(PacketFlag.KEY),
                    PacketSideData.builder().newCodecConfig(new byte[]{0x12}).build());
            assertThrows(MediaException.Malformed.class, () -> aacMuxer.writePacket(truncated));
        }
    }
}

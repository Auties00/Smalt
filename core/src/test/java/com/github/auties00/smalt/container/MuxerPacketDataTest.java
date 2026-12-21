package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.adts.AdtsMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.raw.RawMuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.container.ts.TsMuxerOptions;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.NalConfigs;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The packet data a muxer reads comes from input the caller cannot check, as its track's configuration does (see
 * {@link MuxerCodecConfigTest}): corrupt bytes are {@link MediaException.Malformed}, what the container cannot
 * express {@link MediaException.Unsupported}, and what does not fit its fields {@link MediaException.CapacityExceeded},
 * as {@link Muxer#writePacket(Packet)} documents; {@link IllegalArgumentException} stays for the caller's own mistakes.
 * A muxer that holds packets back for interleaving may report a packet's failure at a later call, so the transport
 * stream checks write the packet and finish.
 */
@DisplayName("packet data a muxer reads")
class MuxerPacketDataTest {
    /** The {@code AudioSpecificConfig} of AAC LC, 44.1 kHz, stereo. */
    private static final byte[] AAC_LC = {0x12, 0x10};

    private static AudioTrack audio(Codec codec, int rate, int channels, byte[] config) {
        return AudioTrack.builder().id(1).codec(codec).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(ChannelLayout.defaultFor(channels)).codecConfig(config).build();
    }

    private static VideoTrack h264() {
        var config = NalConfigs.avcConfig(List.of(new byte[]{0x67, 0x42, 0x00, 0x1E, (byte) 0x80}),
                List.of(new byte[]{0x68, (byte) 0xCE}));
        return VideoTrack.builder().id(1).codec(Codec.H264).timeBase(Rational.timeBaseOf(90_000)).width(64)
                .height(48).codecConfig(config).build();
    }

    private static Packet packet(byte[] data) {
        return new Packet(1, data, 0, 0, 1024, true);
    }

    /**
     * Declares a track, writes one packet and finishes, as one call whose failure the test checks.
     */
    private static void writeAll(Muxer muxer, Track track, Packet packet) throws Exception {
        muxer.addTrack(track);
        muxer.writePacket(packet);
        muxer.finish();
    }

    @Nested
    @DisplayName("AAC framing")
    class Aac {
        @Test
        @DisplayName("ADTS: a frame past 8191 bytes does not fit, a configuration ADTS cannot express is Unsupported")
        void adts() {
            assertThrows(MediaException.CapacityExceeded.class, () -> writeAll(new AdtsMuxer(MediaSink.memory()),
                    audio(Codec.AAC, 44_100, 2, AAC_LC), packet(new byte[8200])));
            assertThrows(MediaException.Unsupported.class, () -> new AdtsMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.AAC, 44_100, 2, new byte[]{0x17, (byte) 0x80, 0, 0, 0})));
            assertThrows(MediaException.Malformed.class, () -> new AdtsMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.AAC, 44_100, 2, new byte[]{0x12})));
            assertThrows(IllegalArgumentException.class, () -> new AdtsMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.AAC, 44_100, 2, null)), "no configuration");
            // channel configuration 0 without the program config element it announces
            assertThrows(MediaException.Malformed.class, () -> new AdtsMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.AAC, 44_100, 2, new byte[]{0x12, 0x00})));
            // 960-sample frames
            var newConfig = new Packet(1, new byte[16], 0, 0, 1024, Set.of(PacketFlag.KEY),
                    PacketSideData.builder().newCodecConfig(new byte[]{0x12, 0x14}).build());
            assertThrows(MediaException.Unsupported.class, () -> writeAll(new AdtsMuxer(MediaSink.memory()),
                    audio(Codec.AAC, 44_100, 2, AAC_LC), newConfig));
        }

        @Test
        @DisplayName("TS: a frame too large for ADTS or LOAS does not fit, a LATM configuration is checked")
        void ts() {
            assertThrows(MediaException.CapacityExceeded.class, () -> writeAll(new TsMuxer(MediaSink.memory()),
                    audio(Codec.AAC, 44_100, 2, AAC_LC), packet(new byte[8200])));
            var latm = TsMuxerOptions.builder().aacFraming(TsMuxerOptions.AacFraming.LATM).build();
            assertThrows(MediaException.CapacityExceeded.class, () -> writeAll(new TsMuxer(MediaSink.memory(), latm),
                    audio(Codec.AAC, 44_100, 2, AAC_LC), packet(new byte[9000])));
            assertThrows(MediaException.Malformed.class, () -> new TsMuxer(MediaSink.memory(), latm)
                    .addTrack(audio(Codec.AAC, 44_100, 2, new byte[]{0x12})));
            assertThrows(MediaException.Unsupported.class, () -> new TsMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.AAC, 44_100, 2, new byte[]{0x12, 0x00})));
            assertDoesNotThrow(() -> writeAll(new TsMuxer(MediaSink.memory(), latm),
                    audio(Codec.AAC, 44_100, 2, AAC_LC), packet(new byte[64])));
        }
    }

    @Nested
    @DisplayName("NAL unit framing")
    class Nal {
        @Test
        @DisplayName("TS: a NAL unit length that overruns its packet is Malformed")
        void ts() {
            assertThrows(MediaException.Malformed.class, () -> writeAll(new TsMuxer(MediaSink.memory()), h264(),
                    new Packet(1, new byte[]{0, 0, 0, 9, 0x65, 1}, 0, 0, 3000, true)));
            assertThrows(MediaException.Malformed.class, () -> writeAll(new TsMuxer(MediaSink.memory()), h264(),
                    new Packet(1, new byte[]{0, 0, 3}, 0, 0, 3000, true)));
        }

        @Test
        @DisplayName("Matroska: a new configuration in a packet that does not parse is Malformed")
        void matroska() {
            var side = PacketSideData.builder().newCodecConfig(new byte[]{1, 2, 3}).build();
            var packet = new Packet(1, new byte[]{0, 0, 0, 2, 0x65, 1}, 0, 0, 3000, Set.of(PacketFlag.KEY), side);
            assertThrows(MediaException.Malformed.class,
                    () -> writeAll(new MatroskaMuxer(MediaSink.memory()), h264(), packet));
        }
    }

    @Nested
    @DisplayName("audio frames")
    class Frames {
        @Test
        @DisplayName("Ogg: a packet that is no Opus packet is Malformed")
        void ogg() {
            assertThrows(MediaException.Malformed.class,
                    () -> writeAll(new OggMuxer(MediaSink.memory()), audio(Codec.OPUS, 48_000, 2, null),
                            packet(new byte[0])));
        }

        @Test
        @DisplayName("WAV: an MP3 packet that does not start with a frame header is Malformed")
        void wavMp3() {
            assertThrows(MediaException.Malformed.class,
                    () -> writeAll(new WavMuxer(MediaSink.memory()), audio(Codec.MP3, 44_100, 2, null),
                            packet(new byte[]{1, 2, 3, 4, 5, 6})));
        }

        @Test
        @DisplayName("WAV: an AAC configuration of an object type WAV does not carry is Unsupported")
        void wavAac() {
            // object type 6 (AAC scalable), 44.1 kHz, stereo
            assertThrows(MediaException.Unsupported.class, () -> new WavMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.AAC, 44_100, 2, new byte[]{0x32, 0x10})));
        }

        @Test
        @DisplayName("MP4: a PCM packet that does not hold whole frames is Malformed")
        void mp4Pcm() {
            assertThrows(MediaException.Malformed.class,
                    () -> writeAll(new Mp4Muxer(MediaSink.memory()), audio(Codec.PCM_S16LE, 8_000, 1, null),
                            packet(new byte[3])));
        }

        @Test
        @DisplayName("raw FLAC: a configuration whose metadata block runs past its end is Malformed")
        void rawFlac() {
            var config = new byte[4 + 4 + 34 + 4];
            config[0] = 'f';
            config[1] = 'L';
            config[2] = 'a';
            config[3] = 'C';
            config[7] = 34;
            config[4 + 4 + 34] = 4; // a VORBIS_COMMENT block header
            config[4 + 4 + 34 + 3] = 100; // of 100 bytes, which the configuration does not hold
            assertThrows(MediaException.Malformed.class, () -> new RawMuxer(MediaSink.memory())
                    .addTrack(audio(Codec.FLAC, 44_100, 2, config)));
        }
    }
}

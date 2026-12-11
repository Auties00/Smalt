package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleEncoder;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoEncoder;
import com.github.auties00.smalt.video.RawVideoFormat;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The streams of every codec the property tests can produce, made once per JVM: Smalt's encoders for the media
 * codecs and Smalt's subtitle encoder for the text codecs.
 */
public final class Catalog {
    private static final Map<Codec, Streams.Encoded> CACHE = new ConcurrentHashMap<>();
    private static final Map<Codec, Streams.Encoded> QUICKTIME_CACHE = new ConcurrentHashMap<>();

    private Catalog() {
        throw new AssertionError();
    }

    /**
     * Returns the codecs a stream can be made of.
     *
     * @return the codecs
     */
    public static List<Codec> smaltCodecs() {
        var codecs = new ArrayList<Codec>();
        for (var codec : Codec.values()) {
            if (VideoEncoders.isSupported(codec) || AudioEncoders.isSupported(codec)
                    || codec == Codec.SUBRIP || codec == Codec.WEBVTT || codec == Codec.ASS) {
                codecs.add(codec);
            }
        }
        return codecs;
    }

    /**
     * Returns the stream of a codec. Video tracks have id 1 and audio and text tracks id 2.
     *
     * @param codec the codec
     * @return the track and its packets
     */
    public static Streams.Encoded stream(Codec codec) throws Exception {
        var cached = CACHE.get(codec);
        if (cached == null) {
            cached = make(codec);
            CACHE.put(codec, cached);
        }
        return cached;
    }

    /**
     * Returns the stream of a codec in a form a container stores: the stream of {@link #stream(Codec)}, except for
     * uncompressed video in a QuickTime movie, whose sample entries store no planar 4:2:0 frames, which is in the
     * 8-bit 4:2:2 layout of the {@code 2vuy} entry instead.
     *
     * @param container the container the stream is written to
     * @param codec the codec
     * @return the track and its packets
     */
    public static Streams.Encoded stream(OutputContainer container, Codec codec) throws Exception {
        if (container == OutputContainer.MOV && codec == Codec.RAW_VIDEO) {
            var cached = QUICKTIME_CACHE.get(codec);
            if (cached == null) {
                cached = rawVideo(RawVideoFormat.of(RawPixelFormat.UYVY422));
                QUICKTIME_CACHE.put(codec, cached);
            }
            return cached;
        }
        return stream(codec);
    }

    private static Streams.Encoded rawVideo(RawVideoFormat format) throws Exception {
        var encoder = new RawVideoEncoder(format, 64, 64, Streams.FRAME_RATE, null);
        var duration = encoder.timeBase().denominator() / (encoder.timeBase().numerator() * 25L);
        var packets = new ArrayList<Packet>();
        for (var frame = 0; frame < 12; frame++) {
            Codecs.encode(encoder, new VideoFrame(Streams.picture(64, 64, frame, 7), frame * duration, duration, true),
                    packet -> packets.add(packet.withTrackId(1)));
        }
        Codecs.finish(encoder, packet -> packets.add(packet.withTrackId(1)));
        var track = VideoTrack.builder().id(1).codec(Codec.RAW_VIDEO).timeBase(encoder.timeBase()).width(64)
                .height(64).frameRate(Streams.FRAME_RATE).codecConfig(encoder.codecConfig().orElseThrow()).build();
        return new Streams.Encoded(track, packets);
    }

    private static Streams.Encoded make(Codec codec) throws Exception {
        if (VideoEncoders.isSupported(codec)) {
            // H.264 and HEVC in file mode: length-prefixed packets with an avcC or hvcC record, and B-frames.
            var realtime = codec != Codec.H264 && codec != Codec.HEVC;
            return Streams.video(codec, 64, 64, 12, builder -> builder.realtime(realtime).threads(1).keyframeInterval(4));
        }
        if (AudioEncoders.isSupported(codec)) {
            var rate = switch (codec) {
                case AMR_NB -> 8000;
                case AMR_WB -> 16_000;
                // 48 kHz is also the rate SMPTE ST 302 carries 16 and 24-bit PCM at in a transport stream
                case OPUS, AC3, EAC3, PCM_S16LE, PCM_S16BE, PCM_S24LE, PCM_S24BE -> 48_000;
                default -> 44_100;
            };
            var mono = switch (codec) {
                case AMR_NB, AMR_WB -> true;
                default -> false;
            };
            var layout = mono ? ChannelLayout.MONO : ChannelLayout.STEREO;
            return Streams.audio(codec, layout, rate, rate / 2, builder -> builder);
        }
        if (codec == Codec.SUBRIP || codec == Codec.WEBVTT || codec == Codec.ASS) {
            var encoder = new SubtitleEncoder(SubtitleEncoder.track(codec, 2));
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < 6; index++) {
                var cue = SubtitleCue.of(index * 400_000L, index * 400_000L + 300_000, "cue " + index + "\nline two");
                packets.add(encoder.encode(cue, SubtitleMarkup.SUBRIP));
            }
            return new Streams.Encoded(encoder.track(), packets);
        }
        throw Skip.now("input:no-stream", "no stream of " + codec);
    }
}

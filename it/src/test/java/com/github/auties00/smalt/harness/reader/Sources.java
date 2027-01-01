package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.MasteringDisplay;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.property.Catalog;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleEncoder;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoEncoders;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The streams the second reader is given: of Smalt's encoders for the codecs it codes, of ffmpeg's for the others that
 * Smalt's muxers store.
 */
final class Sources {
    /** The size of every synthetic picture, with sides that differ so that a swap shows. */
    static final int WIDTH = 96;
    static final int HEIGHT = 64;

    /** The bytes of a packet of sound without a meaning, all as long as the block alignment says. */
    private static final int BLOCK = 212;

    /**
     * A color description in which every value differs from the defaults and from the others: a swap of two of them, or
     * a loss, shows. The chromaticities and the luminances are multiples of the units of the formats.
     */
    static final ColorInfo COLOR = new ColorInfo(MatrixCoefficients.BT2020_NCL, ColorRange.FULL,
            ColorPrimaries.SMPTE432, TransferCharacteristics.PQ, ChromaSiting.TOP_LEFT,
            Optional.of(new MasteringDisplay(new Chromaticity(0.68, 0.32), new Chromaticity(0.265, 0.69),
                    new Chromaticity(0.15, 0.06), new Chromaticity(0.3127, 0.329), 987, 0.0123)),
            Optional.of(new ContentLightLevel(1234, 567)));

    private Sources() {
        throw new AssertionError();
    }

    /** {@return the codecs there is a stream of} */
    static boolean exists(Codec codec) {
        return Catalog.smaltCodecs().contains(codec) || codec == Codec.MOV_TEXT || made(codec) != null || opaque(codec);
    }

    /**
     * Returns the stream of a codec, with id 1 for a video, 2 for an audio and 3 for a subtitle track.
     *
     * @param container the container it is written to
     * @param codec the codec
     * @return the stream
     */
    static Streams.Encoded stream(OutputContainer container, Codec codec) throws Exception {
        if (codec == Codec.RAW_VIDEO) {
            return Catalog.stream(container, codec);
        }
        if (VideoEncoders.isSupported(codec)) {
            // B-frames for the codecs that have them, so that the two kinds of times differ
            var realtime = codec != Codec.H264 && codec != Codec.HEVC;
            return Streams.video(codec, WIDTH, HEIGHT, 12, builder -> {
                builder.realtime(realtime).threads(1).keyframeInterval(4);
                if (codec != Codec.VP8 && codec != Codec.MJPEG) {
                    // the coded stream says the same as the track, since a reader may believe either
                    builder.color(COLOR);
                }
                return builder;
            });
        }
        if (AudioEncoders.isSupported(codec)) {
            var rate = switch (codec) {
                case AMR_NB -> 8000;
                case AMR_WB -> 16_000;
                // the only rate Opus has, and one that SMPTE ST 302 carries PCM at
                case OPUS, PCM_S16LE, PCM_S16BE, PCM_S24LE, PCM_S24BE -> 48_000;
                default -> 32_000;
            };
            var layout = codec == Codec.AMR_NB || codec == Codec.AMR_WB ? ChannelLayout.MONO : ChannelLayout.STEREO;
            return audio(codec, layout, rate, rate / 2);
        }
        if (codec.kind() == TrackKind.DATA && made(codec) == null && !opaque(codec)) {
            var encoder = new SubtitleEncoder(SubtitleEncoder.track(codec, 3));
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < 5; index++) {
                // gaps and lengths that all differ
                var start = 100_000L + index * 400_000L + index * index * 10_000L;
                packets.add(encoder.encode(SubtitleCue.of(start, start + 200_000 + index * 20_000L, "cue " + index),
                        SubtitleMarkup.SUBRIP));
            }
            return new Streams.Encoded(encoder.track(), packets);
        }
        if (opaque(codec)) {
            return unopened(container, codec);
        }
        var stream = Streams.demuxed(Corpus.file(made(codec)), codec, codec.kind() == TrackKind.VIDEO ? 1 : codec.kind()
                == TrackKind.AUDIO ? 2 : 3);
        return stream.track() instanceof com.github.auties00.smalt.track.DataTrack data ? new Streams.Encoded(data
                .toBuilder().id(3).build(), stream.packets()) : stream;
    }

    /**
     * {@return whether no tool here writes a codec, so that its packets are bytes without a meaning: a muxer stores
     * them as they are, and what is judged is where, when and under which name}
     */
    static boolean opaque(Codec codec) {
        return switch (codec) {
            case RV30, RV40, COOK, SIPR, RALF, RA_288, ATRAC1, WMA_PRO, WMA_VOICE, WMA_LOSSLESS, PGS,
                 HDMV_TEXT_SUBTITLE, BMP_SUBTITLE, CEA_608, CEA_708, DATA -> true;
            default -> false;
        };
    }

    private static Streams.Encoded unopened(OutputContainer container, Codec codec) throws Exception {
        var video = codec.kind() == TrackKind.VIDEO;
        var id = video ? 1 : codec.kind() == TrackKind.AUDIO ? 2 : 3;
        var random = new java.util.Random(codec.ordinal());
        var packets = new ArrayList<Packet>();
        var length = codec == Codec.ATRAC1 ? 512L : 40L;
        for (var index = 0; index < 12; index++) {
            var data = switch (codec) {
                // the packets of a stream with a block alignment are as long
                case WMA_PRO, WMA_VOICE, WMA_LOSSLESS, COOK, SIPR, RALF, RA_288 -> new byte[BLOCK];
                // a frame of 512 samples of two channels, of 212 bytes each
                case ATRAC1 -> new byte[2 * BLOCK];
                case CEA_608, CEA_708 -> new byte[]{(byte) 0xFC, (byte) (0x20 + index), (byte) (0x41 + index)};
                default -> new byte[100 + 7 * index];
            };
            if (codec == Codec.PGS) {
                // one segment: its type, its length and its body
                random.nextBytes(data);
                data[0] = 0x15;
                data[1] = (byte) (data.length - 3 >> 8);
                data[2] = (byte) (data.length - 3);
            } else if (data.length > 3) {
                random.nextBytes(data);
            }
            packets.add(new Packet(id, data, index * length, Packet.NO_TIMESTAMP, length, index % 4 == 0 || !video));
        }
        var base = new com.github.auties00.smalt.track.Rational(1, codec == Codec.ATRAC1 ? 44_100 : 1000);
        var track = switch (codec.kind()) {
            case VIDEO -> com.github.auties00.smalt.track.VideoTrack.builder().id(id).codec(codec).timeBase(base)
                    .width(WIDTH).height(HEIGHT).codecConfig(renamed(Codec.RV10, "RV10", codec.name())).build();
            case AUDIO -> {
                var builder = AudioTrack.builder().id(id).codec(codec).timeBase(base).sampleRate(44_100)
                        .layout(ChannelLayout.STEREO);
                switch (codec) {
                    case ATRAC1 -> {
                    }
                    case WMA_PRO -> builder.codecConfig(format(0x162, 18));
                    case WMA_LOSSLESS -> builder.codecConfig(format(0x163, 18));
                    case WMA_VOICE -> builder.codecConfig(format(0xA, 46));
                    default -> builder.codecConfig(realAudio(codec));
                }
                yield builder.build();
            }
            default -> {
                var builder = com.github.auties00.smalt.track.DataTrack.builder().id(id).codec(codec).timeBase(base);
                if (codec == Codec.HDMV_TEXT_SUBTITLE) {
                    // a dialog style segment: its type, its length and its body
                    builder.codecConfig(new byte[]{(byte) 0x81, 0, 4, 0, 0, 0, 0});
                }
                if (codec == Codec.DATA) {
                    // the containers name such a stream themselves: a codec identifier, a sample entry of timed data
                    switch (container.format()) {
                        case MATROSKA -> builder.handler("D_WEBVTT/METADATA");
                        case MP4 -> builder.handler("meta").format("gpmd");
                        default -> {
                        }
                    }
                }
                yield builder.build();
            }
        };
        return new Streams.Encoded(track, packets);
    }

    /** {@return the configuration of a RealVideo stream with another version in its name} */
    private static byte[] renamed(Codec codec, String from, String to) throws Exception {
        var config = Streams.demuxed(Corpus.file(made(codec)), codec, 1).track().codecConfig().orElseThrow().clone();
        var text = new String(config, java.nio.charset.StandardCharsets.ISO_8859_1);
        return text.replace(from, to).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /**
     * {@return a WAVEFORMATEX of stereo at 44.1 kHz: its extra bytes start with the sample size and the speakers}
     */
    private static byte[] format(int tag, int extra) {
        return java.nio.ByteBuffer.allocate(18 + extra).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort((short) tag)
                .putShort((short) 2).putInt(44_100).putInt(5300).putShort((short) BLOCK).putShort((short) 16)
                .putShort((short) extra).putShort((short) 16).putInt(3).array();
    }

    /** {@return the real_audio_v5_props_t of a stream of stereo at 44.1 kHz, big endian, without an interleaving} */
    private static byte[] realAudio(Codec codec) {
        var name = switch (codec) {
            case COOK -> "cook";
            case SIPR -> "sipr";
            case RALF -> "LSD:";
            default -> "28_8";
        };
        return java.nio.ByteBuffer.allocate(78).put(".ra\375".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
                .putShort((short) 5).putShort((short) 0)
                .put(".ra5".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(0).putShort((short) 5).putInt(78).putShort((short) 0).putInt(BLOCK).put(new byte[12])
                .putShort((short) 1).putShort((short) BLOCK).putShort((short) BLOCK).putShort((short) 0)
                .put(new byte[6]).putShort((short) 44_100).putShort((short) 0).putShort((short) 16)
                .putShort((short) 2).put("genr".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).put(name.getBytes(
                        java.nio.charset.StandardCharsets.US_ASCII)).put(new byte[3]).put((byte) 0).putInt(0).array();
    }

    /** {@return ffmpeg's file of a codec Smalt does not code, or {@code null} for the others} */
    static java.nio.file.Path original(Codec codec) throws Exception {
        return AudioEncoders.isSupported(codec) || VideoEncoders.isSupported(codec) || made(codec) == null ? null
                : Corpus.file(made(codec));
    }

    /** Codes audio with Smalt's encoder, on a track that declares the delay of the encoder as every caller must. */
    static Streams.Encoded audio(Codec codec, ChannelLayout layout, int rate, int frames) throws Exception {
        var encoded = Streams.audio(codec, layout, rate, frames, builder -> builder);
        if (codec == Codec.OPUS) {
            // OpusHead declares it
            return encoded;
        }
        var track = (AudioTrack) encoded.track();
        var options = com.github.auties00.smalt.audio.AudioEncoderOptions.of(rate, layout);
        try (var encoder = AudioEncoders.create(codec, options)) {
            return new Streams.Encoded(track.toBuilder().skipSamples(encoder.delay()).build(), encoded.packets());
        }
    }

    /** Returns how ffmpeg makes a stream of a codec Smalt does not code, or {@code null}. */
    private static Recipe made(Codec codec) {
        return switch (codec) {
            case MPEG1_VIDEO -> video("mpeg1video", "mkv", "yuv420p", WIDTH, HEIGHT);
            case MPEG2_VIDEO -> video("mpeg2video", "mkv", "yuv420p", WIDTH, HEIGHT);
            case MPEG4_PART2 -> video("mpeg4", "mkv", "yuv420p", WIDTH, HEIGHT, "-bf", "2");
            // H.263 codes five sizes only
            case H263 -> video("h263", "mov", "yuv420p", 176, 144);
            case FFV1 -> video("ffv1", "mkv", "yuv422p10le", WIDTH, HEIGHT);
            case THEORA -> video("libtheora", "mkv", "yuv420p", WIDTH, HEIGHT);
            case RV10 -> Recipe.hosted("smalt-mkvcodec-rv10.mkv");
            case RV20 -> Recipe.hosted("smalt-mkvcodec-rv20-lpcj.mkv");
            case RA_144 -> Recipe.hosted("smalt-mkvcodec-ra144.mkv");
            case VVC -> Recipe.hosted("mpegff-vvc_basic_track.mp4");
            case MP2 -> audio("mp2", "mka", 44_100);
            case DTS -> audio("dca", "mka", 48_000);
            case TRUEHD -> audio("truehd", "mka", 48_000);
            case MLP -> audio("mlp", "mka", 48_000);
            case WMA_V1 -> audio("wmav1", "mka", 44_100);
            case WMA_V2 -> audio("wmav2", "mka", 44_100);
            case ATRAC3 -> Recipe.hosted("wav-fate-atrac3-mc_sich_at3_066_small.wav");
            case ATRAC3PLUS -> Recipe.hosted("wav-samples-atrac3p-SND0.at3");
            case USF -> Recipe.hosted("smalt-mkvcodec-usf.mkv");
            case KATE -> Recipe.hosted("smalt-kate-srt.mkv");
            case TTML -> Recipe.hosted("mpegff-19_ttml.mp4");
            case TTA -> audio("tta", "mka", 44_100);
            default -> null;
        };
    }

    private static Recipe video(String encoder, String extension, String pixels, int width, int height,
                                String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc2=size=" + width + "x" + height
                + ":rate=25:duration=0.48", "-pix_fmt", pixels, "-c:v", encoder, "-g", "4"));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    private static Recipe audio(String encoder, String extension, int rate) {
        return Recipe.ffmpeg(extension, "-f", "lavfi", "-i", "aevalsrc=0.4*sin(2*PI*440*t)|0.3*sin(2*PI*1250*t):s="
                + rate, "-c:a", encoder, "-strict", "-2", "-frames:a", "20");
    }
}

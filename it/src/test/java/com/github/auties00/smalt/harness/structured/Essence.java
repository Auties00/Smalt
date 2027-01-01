package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoEncoders;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The coded streams descriptions are made of, by Smalt's encoders or by those of ffmpeg. Coding is the slow part, so
 * the streams of the last descriptions are kept, and those of ffmpeg are files of the shared corpus.
 *
 * @param codec the codec
 * @param outside whether ffmpeg codes it
 * @param rate the sample rate, or 0
 * @param channels the channels, or 0
 * @param length the pictures or the samples of a channel
 * @param size the width and the height, for example {@code 64x64}
 * @param group the structure of the pictures: the distance of the key frames, with {@code b} where they are reordered
 */
record Essence(Codec codec, boolean outside, int rate, int channels, int length, String size, String group) {
    /** The streams kept in memory, of some tens of kilobytes each. */
    private static final int KEPT = 200;

    private static final Map<Essence, Streams.Encoded> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Essence, Streams.Encoded> eldest) {
            return size() > KEPT;
        }
    };

    /** Whether Smalt or ffmpeg codes a codec. */
    static boolean codes(Codec codec, boolean outside) {
        return outside ? encoder(codec) != null : VideoEncoders.isSupported(codec) || AudioEncoders.isSupported(codec);
    }

    private static String encoder(Codec codec) {
        return switch (codec) {
            case H264 -> "libx264";
            case HEVC -> "libx265";
            case VP8 -> "libvpx";
            case VP9 -> "libvpx-vp9";
            case AV1 -> "libaom-av1";
            case AAC -> "aac";
            case MP3 -> "libmp3lame";
            case OPUS -> "libopus";
            case VORBIS -> "libvorbis";
            case AC3 -> "ac3";
            case EAC3 -> "eac3";
            case FLAC -> "flac";
            case ALAC -> "alac";
            case PCM_S16LE -> "pcm_s16le";
            case PCM_S16BE -> "pcm_s16be";
            default -> null;
        };
    }

    /** {@return the rates a codec is made in, the usual one first} */
    static List<Integer> rates(Codec codec) {
        return switch (codec) {
            case AMR_NB -> List.of(8000);
            case AMR_WB -> List.of(16_000);
            // RFC 6716 section 2: 8, 12, 16, 24 and 48 kHz, and a file always counts in 48 kHz
            case OPUS -> List.of(48_000);
            // ATSC A/52 section 5.4.1.3
            case AC3, EAC3 -> List.of(48_000, 44_100, 32_000);
            // ISO/IEC 11172-3 and 13818-3
            case MP3 -> List.of(44_100, 48_000, 32_000, 22_050, 24_000, 16_000);
            case AAC -> List.of(44_100, 48_000, 32_000, 22_050, 24_000, 16_000, 11_025, 8000, 96_000);
            default -> List.of(44_100, 48_000, 32_000, 22_050, 24_000, 16_000, 11_025, 8000, 96_000, 192_000);
        };
    }

    static int channels(Codec codec) {
        return codec == Codec.AMR_NB || codec == Codec.AMR_WB ? 1 : 2;
    }

    Streams.Encoded stream() throws Exception {
        var known = CACHE.get(this);
        if (known == null) {
            known = outside ? Streams.demuxed(file(), codec, 1) : codec.kind() == TrackKind.VIDEO ? pictures()
                    : Streams.audio(codec, ChannelLayout.defaultFor(channels), rate, length, options -> options);
            CACHE.put(this, known);
        }
        return known;
    }

    /** Returns the stream, repeated, with its end. */
    Streams.Encoded stream(int times) throws Exception {
        var stream = repeated(stream(), times);
        return codec == Codec.OPUS && !outside ? ended(stream, times) : stream;
    }

    /**
     * Says of Opus where the sound ends in its last packet, as AudioWriter does with what the encoder gives: the encoder
     * fills the packet with silence and does not say so, and then no file can.
     */
    private Streams.Encoded ended(Streams.Encoded stream, int times) throws Exception {
        var head = stream.track().codecConfig().orElseThrow();
        var rest = length + (head[10] & 0xFFL | (head[11] & 0xFFL) << 8);
        // all times but the last are played whole
        rest += (times - 1) * stream().packets().stream().mapToLong(Packet::duration).sum();
        var packets = new ArrayList<Packet>();
        for (var packet : stream.packets()) {
            if (rest <= 0) {
                break;
            }
            packets.add(packet.withTiming(packet.pts(), packet.dts(), Math.min(rest, packet.duration())));
            rest -= packet.duration();
        }
        return new Streams.Encoded(stream.track(), packets);
    }

    private Streams.Encoded pictures() throws Exception {
        var sides = size.split("x");
        var reordered = group.endsWith("b");
        // H.264 and HEVC reorder pictures only when they need not come out at once
        var realtime = !reordered && codec != Codec.H264 && codec != Codec.HEVC;
        return Streams.video(codec, Integer.parseInt(sides[0]), Integer.parseInt(sides[1]), length, options -> options
                .realtime(realtime).threads(1).keyframeInterval(Integer.parseInt(group.replace("b", ""))));
    }

    /** Returns the file ffmpeg codes the stream into. */
    Path file() throws Exception {
        return Corpus.file(recipe());
    }

    /** Returns how ffmpeg codes this, without the file it goes into. */
    List<String> arguments() {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i"));
        if (codec.kind() == TrackKind.VIDEO) {
            arguments.addAll(List.of("testsrc2=size=" + size + ":rate=25", "-frames:v", Integer.toString(length),
                    "-pix_fmt", "yuv420p", "-c:v", encoder(codec), "-g", group.replace("b", ""), "-threads", "1"));
            switch (codec) {
                case H264 -> arguments.addAll(List.of("-bf", group.endsWith("b") ? "2" : "0"));
                case HEVC -> arguments.addAll(List.of("-x265-params", "log-level=error:pools=1:frame-threads=1:bframes="
                        + (group.endsWith("b") ? 2 : 0)));
                case AV1 -> arguments.addAll(List.of("-cpu-used", "8"));
                default -> {
                }
            }
            return arguments;
        }
        // a tone for each channel with bursts, which make coders switch their blocks, and with noise, so that no two
        // moments and no two channels are alike
        var tones = new ArrayList<String>();
        for (var channel = 0; channel < channels; channel++) {
            tones.add("0.3*sin(2*PI*" + (300 + 170 * channel) + "*t)+0.15*sin(2*PI*3100*t)*gt(mod(t\\,0.37)\\,0.3)"
                    + "+0.05*random(" + channel + ")"
                    // of six channels coders keep only the deep tones of this one
                    + (channels == 6 && channel == 3 ? "+0.3*sin(2*PI*60*t)" : ""));
        }
        arguments.addAll(List.of("aevalsrc=" + String.join("|", tones) + ":s=" + rate, "-af", "atrim=end_sample="
                + length, "-c:a", encoder(codec)));
        return arguments;
    }

    /** Returns how ffmpeg codes this into a file that gives the packets back as they were coded. */
    Recipe recipe() {
        return Recipe.ffmpeg(switch (codec) {
            case VP8 -> "webm";
            case MP3 -> "mp3";
            case OPUS, VORBIS -> "ogg";
            case FLAC -> "flac";
            case PCM_S16LE -> "wav";
            case PCM_S16BE -> "aiff";
            // Smalt opens no bare frames of these, and the times of Matroska are rounded
            case AC3, EAC3 -> "mp4";
            default -> codec.kind() == TrackKind.VIDEO ? "mp4" : "m4a";
        }, arguments().toArray(String[]::new));
    }

    /** Plays a stream several times over: its packets again, each time later by its length. */
    private static Streams.Encoded repeated(Streams.Encoded stream, int times) {
        if (times == 1 || stream.packets().isEmpty()) {
            return stream;
        }
        // the last packet may be cut short, and what follows it here comes after the whole of it; one of a lossless codec
        // holds no more than it lasts, and a gap would follow it, which a player fills with silence
        var lossless = stream.track().codec() == Codec.ALAC || stream.track().codec() == Codec.FLAC
                || stream.track().codec().isPcm();
        var usual = stream.packets().stream().mapToLong(Packet::duration).max().orElse(0);
        var cut = lossless ? 0 : usual - stream.packets().getLast().duration();
        var length = cut;
        for (var packet : stream.packets()) {
            length += packet.duration();
        }
        var last = stream.packets().size() - 1;
        var packets = new ArrayList<Packet>();
        for (var time = 0; time < times; time++) {
            for (var index = 0; index <= last; index++) {
                var packet = stream.packets().get(index);
                var side = packet.sideData();
                if (side.discardStart() != 0 && time > 0 || side.discardEnd() != 0 && time < times - 1) {
                    // only the ends of the whole are trimmed
                    packet = packet.withSideData(PacketSideData.NONE);
                }
                packets.add(packet.withTiming(packet.pts() + time * length, packet.dts() == Packet.NO_TIMESTAMP
                        ? packet.dts() : packet.dts() + time * length, packet.duration()
                        + (index == last && time < times - 1 ? cut : 0)));
            }
        }
        var track = switch (stream.track()) {
            case AudioTrack audio -> audio.toBuilder().duration(-1).build();
            case VideoTrack video -> video.toBuilder().duration(-1).build();
            default -> stream.track();
        };
        return new Streams.Encoded(track, packets);
    }

    static String name(Codec codec) {
        return codec.name().toLowerCase(Locale.ROOT);
    }
}

package com.github.auties00.smalt.harness.siblings;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The audio codecs behind {@link AudioEncoder} and {@link AudioDecoder}: the same calls get the documented answers from
 * each, siblings report the same damage, and what one takes and another refuses goes into the report.
 */
@Tag("harness")
@Tag("harness-siblings")
@DisplayName("Siblings match: audio codecs")
class AudioSiblingsTest {
    /** The packets decoded: enough for the state of the overlap to settle before and after the damaged one. */
    private static final int PACKETS = 30;

    private static final int DAMAGED = 15;

    @TestFactory
    @DisplayName("encoders answer the same calls alike")
    Stream<DynamicTest> encoders() throws Exception {
        return Check.of(AudioSiblingsTest.class).cases("contract", List.of(
                new Case<>("audio-encoder", "ac3-eac3", List.of(Codec.AC3, Codec.EAC3)),
                new Case<>("audio-encoder", "flac-alac", List.of(Codec.FLAC, Codec.ALAC)),
                new Case<>("audio-encoder", "aac-mp3-opus-vorbis", List.of(Codec.AAC, Codec.MP3, Codec.OPUS,
                        Codec.VORBIS))), AudioSiblingsTest::encoder);
    }

    @TestFactory
    @DisplayName("decoders answer the same calls alike and report the same damage")
    Stream<DynamicTest> decoders() throws Exception {
        return Check.of(AudioSiblingsTest.class).cases("damage", List.of(
                new Case<>("audio-decoder", "ac3-eac3", new Family(List.of("matroska/ac3",
                        "matroska/eac3"), true)),
                new Case<>("audio-decoder", "aac-heaac-usac", new Family(List.of("mp4/aac",
                        "mp4/heaac", "mp4/usac"), true)),
                // FLAC has checksums and ALAC none
                new Case<>("audio-decoder", "flac-alac", new Family(List.of("flac/flac", "mp4/alac"), false)),
                // any bytes are an Opus packet (RFC 6716 4.1), an empty one stands for a lost one, and Vorbis lets a
                // packet end anywhere
                new Case<>("audio-decoder", "opus-vorbis-mp3", new Family(List.of("ogg/opus", "ogg/vorbis",
                        "mp3/mp3"), false))),
                AudioSiblingsTest::decoder);
    }

    @FunctionalInterface
    private interface Use {
        String apply(AudioEncoder encoder, List<Packet> packets) throws Exception;
    }

    private static String use(Codec codec, int rate, ChannelLayout layout, Consumer<AudioEncoderOptions.Builder> more,
                              Use use) throws Exception {
        var options = AudioEncoderOptions.of(rate, layout).toBuilder();
        more.accept(options);
        try (var encoder = AudioEncoders.create(codec, options.build())) {
            return use.apply(encoder, new ArrayList<>());
        }
    }

    private static String use(Codec codec, Use use) throws Exception {
        return use(codec, 48_000, ChannelLayout.STEREO, options -> {
        }, use);
    }

    private static AudioBuffer noise(ChannelLayout layout, int rate, int frames) {
        var buffer = new AudioBuffer(layout, rate, frames);
        var random = new Random(3);
        for (var plane : buffer.planes()) {
            for (var frame = 0; frame < frames; frame++) {
                plane[frame] = random.nextFloat() - 0.5f;
            }
        }
        buffer.setFrames(frames);
        return buffer;
    }

    private static void encoder(List<Codec> codecs, CaseRun run) throws Exception {
        var members = new Members<>(run, codecs);
        members.require("other-rate", List.of("IllegalArgumentException"), codec -> use(codec, (encoder, packets) -> {
            encoder.encode(noise(ChannelLayout.STEREO, 44_100, 100));
            return "taken";
        }));
        members.require("other-layout", List.of("IllegalArgumentException"), codec -> use(codec, (encoder, packets) -> {
            encoder.encode(noise(ChannelLayout.MONO, 48_000, 100));
            return "taken";
        }));
        members.require("null-buffer", List.of("NullPointerException"), codec -> use(codec, (encoder, packets) -> {
            encoder.encode((AudioBuffer) null);
            return "taken";
        }));
        members.require("poll-first", List.of("null"), codec -> use(codec, (encoder, packets) ->
                String.valueOf(encoder.poll())));
        members.same("finish-nothing", codec -> use(codec, (encoder, packets) -> {
            Codecs.finish(encoder, packets::add);
            return packets.isEmpty() ? "no packet" : "packets";
        }));
        members.require("after-finish", List.of("IllegalStateException", "goes on"), codec -> use(codec,
                (encoder, packets) -> {
                    Codecs.encode(encoder, noise(ChannelLayout.STEREO, 48_000, 5000), packets::add);
                    Codecs.finish(encoder, packets::add);
                    Codecs.encode(encoder, noise(ChannelLayout.STEREO, 48_000, 5000), packets::add);
                    return "goes on";
                }));
        members.require("bitrate-zero", List.of("IllegalArgumentException", "Unsupported.Feature"), codec -> use(codec,
                (encoder, packets) -> {
                    encoder.setTargetBitrate(0);
                    return "taken";
                }));
        members.require("bitrate-change", List.of("follows", "Unsupported.Feature"), codec -> use(codec, 48_000,
                ChannelLayout.STEREO, options -> {
            if (codec != Codec.FLAC && codec != Codec.ALAC) {
                options.bitrate(96_000);
            }
        }, (encoder, packets) -> {
            Codecs.encode(encoder, noise(ChannelLayout.STEREO, 48_000, 48_000), packets::add);
            var before = packets.stream().mapToInt(Packet::size).sum();
            encoder.setTargetBitrate(192_000);
            Codecs.encode(encoder, noise(ChannelLayout.STEREO, 48_000, 48_000), packets::add);
            var after = packets.stream().mapToInt(Packet::size).sum() - before;
            // twice the rate for noise: less than half of the step is no answer to the call
            return after > 1.5 * before ? "follows" : "does not follow";
        }));
        members.require("samples-that-are-no-number", List.of("packets", "IllegalArgumentException"), codec ->
                use(codec, (encoder, packets) -> {
                    var buffer = noise(ChannelLayout.STEREO, 48_000, 5000);
                    buffer.plane(0)[2000] = Float.NaN;
                    buffer.plane(1)[2500] = Float.POSITIVE_INFINITY;
                    Codecs.encode(encoder, buffer, packets::add);
                    Codecs.finish(encoder, packets::add);
                    return "packets";
                }));
        for (var rate : List.of(8000, 11_025, 16_000, 22_050, 32_000, 44_100, 88_200, 96_000, 192_000)) {
            members.report("rate-" + rate, codec -> use(codec, rate, ChannelLayout.STEREO, options -> {
            }, (encoder, packets) -> encoder.sampleRate() == rate ? "taken" : "coded at another rate"));
        }
        for (var channels : List.of(1, 3, 4, 5, 6, 7, 8)) {
            members.report("channels-" + channels, codec -> use(codec, 48_000, ChannelLayout.defaultFor(channels),
                    options -> {
                    }, (encoder, packets) -> "taken"));
        }
        members.report("integer-input", codec -> use(codec, (encoder, packets) -> Boolean.toString(
                encoder.supportsIntegerInput())));
        members.report("double-input", codec -> use(codec, (encoder, packets) -> Boolean.toString(
                encoder.supportsDoubleInput())));
        members.report("codec-config", codec -> use(codec, (encoder, packets) -> encoder.codecConfig().isPresent()
                ? "has one" : "has none"));
    }

    /**
     * Codecs of one family.
     *
     * @param formats their files
     * @param alike whether their streams give a decoder the same means to notice damage
     */
    private record Family(List<String> formats, boolean alike) {
    }

    private static Samples.Sample sample(String format) {
        return Samples.audio().stream().filter(sample -> sample.format().equals(format)).findFirst().orElseThrow();
    }

    private static void decoder(Family family, CaseRun run) throws Exception {
        var members = new Members<>(run, family.formats());
        members.require("repeatable", List.of("nothing wrong"), format -> decode(format, packets -> {
        }));
        var damages = new LinkedHashMap<String, UnaryOperator<byte[]>>();
        damages.put("empty-packet", data -> new byte[0]);
        damages.put("garbage", data -> {
            new Random(11).nextBytes(data);
            return data;
        });
        damages.put("cut", data -> Arrays.copyOf(data, data.length / 2));
        damages.put("changed", data -> {
            for (var index = data.length / 2; index < data.length / 2 + 4; index++) {
                data[index] ^= 0x55;
            }
            return data;
        });
        for (var damage : damages.entrySet()) {
            Throwing.Function<String, String> question = format -> decode(format, packets -> packets.set(DAMAGED,
                    packets.get(DAMAGED).withData(damage.getValue().apply(packets.get(DAMAGED).data().clone()))));
            if (family.alike()) {
                members.same(damage.getKey(), question);
            } else {
                members.report(damage.getKey(), question);
            }
        }
        // the codecs look at different bits first, so one packet of noise reaches little of them
        members.report("noise", format -> decode(format, packets -> {
            for (var index = 1; index < PACKETS; index++) {
                var data = new byte[1 + 37 * index % 400];
                new Random(index).nextBytes(data);
                packets.set(index, packets.get(index).withData(data));
            }
        }));
        members.report("conceals", format -> with(format, decoder -> Boolean.toString(decoder.supportsConcealment())));
        members.report("integer-output", format -> with(format, decoder -> Boolean.toString(
                decoder.supportsIntegerOutput())));
        members.report("double-output", format -> with(format, decoder -> Boolean.toString(
                decoder.supportsDoubleOutput())));
    }

    private static String with(String format, Throwing.Function<AudioDecoder,
            String> question) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Corpus.file(sample(format).seconds(Samples.SHORT))));
             var decoder = AudioDecoders.create((AudioTrack) demuxer.tracks().getFirst())) {
            return question.apply(decoder);
        }
    }

    /** Decodes a stream with a change and says what a caller sees of it. */
    private static String decode(String format, Consumer<List<Packet>> change) throws Exception {
        var packets = new ArrayList<Packet>();
        AudioTrack track;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Corpus.file(sample(format).seconds(
                Samples.SHORT))))) {
            track = (AudioTrack) demuxer.tracks().getFirst();
            while (packets.size() < PACKETS) {
                packets.add(demuxer.read());
            }
        }
        var clean = play(track, packets, new TreeSet<>());
        change.accept(packets);
        var exceptions = new TreeSet<String>();
        var damaged = play(track, packets, exceptions);
        if (!exceptions.isEmpty()) {
            return "reported as " + String.join(" and ", exceptions);
        }
        return Arrays.equals(clean, damaged) ? "nothing wrong" : damaged.length < clean.length
                ? "samples missing, nothing reported" : "other samples, nothing reported";
    }

    private static float[] play(AudioTrack track, List<Packet> packets, TreeSet<String> exceptions) throws Exception {
        var samples = new float[1 << 20];
        var count = new int[1];
        Throwing.Consumer<AudioBuffer> output = buffer -> {
            for (var frame = 0; frame < buffer.frames() && count[0] < samples.length; frame++) {
                samples[count[0]++] = buffer.plane(0)[frame];
            }
        };
        try (var decoder = AudioDecoders.create(track)) {
            for (var packet : packets) {
                try {
                    Codecs.decode(decoder, packet, output);
                } catch (MediaException reported) {
                    exceptions.add(reported.getClass().getSimpleName());
                    Codecs.drain(decoder, output);
                }
            }
            Codecs.finish(decoder, output);
        }
        return Arrays.copyOf(samples, count[0]);
    }
}

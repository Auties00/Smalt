package com.github.auties00.smalt.harness.siblings;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.voice.EchoCancellation;
import com.github.auties00.smalt.audio.voice.GainControl;
import com.github.auties00.smalt.audio.voice.NoiseSuppression;
import com.github.auties00.smalt.audio.voice.VoiceProcessor;
import com.github.auties00.smalt.audio.voice.VoiceProcessorOptions;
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
import java.util.Locale;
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

    /** The settings of the voice stages beside the gain. */
    private record Voice(NoiseSuppression noise, GainControl gain, EchoCancellation echo, int channels, boolean each, boolean detects,
                         int highPass, float after) {
        private VoiceProcessorOptions.Builder options() {
            return VoiceProcessorOptions.builder().captureChannels(channels).multichannelCapture(each).noiseSuppression(noise)
                    .gainControl(gain).echoCancellation(echo).voiceDetection(detects).highPassFilter(highPass > 0)
                    .highPassFilterFullBand(highPass > 1).postGain(after);
        }
    }

    private static final List<Integer> VOICE_RATES = List.of(8_000, 16_000, 32_000, 44_100, 48_000);

    /**
     * A gain before the voice stages is the same as a sound that comes in louder by it: sample for sample, in every channel, at
     * every rate and whatever stages are on, for {@link VoiceProcessor}. What the stages make of a level cancels out.
     */
    @TestFactory
    @DisplayName("the gain before the voice stages is that of a louder sound, beside every stage")
    Stream<DynamicTest> voice() throws Exception {
        var cases = new ArrayList<Case<NoiseSuppression>>();
        for (var noise : NoiseSuppression.values()) {
            cases.add(new Case<>("voice-gain", "noise-suppression-" + noise.name().toLowerCase(Locale.ROOT), noise));
        }
        return Check.of(AudioSiblingsTest.class).cases("contract", cases, (noise, run) -> {
            var wrong = new java.util.TreeMap<String, String>();
            var count = 0;
            var turn = 0;
            for (var gain : GainControl.values()) {
                for (var echo : EchoCancellation.values()) {
                    for (var layout = 0; layout < 3; layout++) {
                        for (var rest = 0; rest < 12; rest++) {
                            var voice = new Voice(noise, gain, echo, layout == 0 ? 1 : 2, layout == 2, rest % 2 == 1, rest / 2 % 3,
                                    rest / 6 == 1 ? 0.5f : 1);
                            // without a stage that works on bands every pair of rates, else each in turn
                            var every = noise == NoiseSuppression.OFF && gain == GainControl.OFF && echo == EchoCancellation.OFF;
                            for (var pair = 0; pair < (every ? 25 : 1); pair++) {
                                var rates = every ? pair : turn++ % 25;
                                var from = VOICE_RATES.get(rates / 5);
                                var to = VOICE_RATES.get(rates % 5);
                                // the product of an odd factor is no whole number: only floats hold it, rounded, and a stage
                                // that adapts to the level, or the filter of whole numbers, makes more of that
                                var linear = every && voice.highPass == 0;
                                var factor = linear ? List.of(2f, 0.7f, 0.5f, 3.3f, 4f, 1.5f).get(count % 6) : List.of(2f, 0.5f, 4f)
                                        .get(count % 3);
                                var odd = linear && count % 2 == 1;
                                var off = voice(voice, from, to, factor, !odd && count / (linear ? 2 : 1) % 2 == 1);
                                count++;
                                if (off != null) {
                                    wrong.putIfAbsent("pre-gain." + from + "-" + to, from + " to " + to + " Hz, " + voice + ", a"
                                            + " gain of " + factor + ": " + off);
                                }
                            }
                        }
                    }
                }
            }
            run.measure("combinations", count);
            for (var from : VOICE_RATES) {
                for (var to : VOICE_RATES) {
                    var rule = "pre-gain." + from + "-" + to;
                    run.expect(rule, !wrong.containsKey(rule), wrong.get(rule));
                }
            }
        });
    }

    /** Compares a gain with a louder sound, as 16-bit samples or as floats; returns what is wrong, or {@code null}. */
    private static String voice(Voice voice, int from, int to, float gain, boolean shorts) {
        var asked = new VoiceProcessor(voice.options().captureSampleRate(from).outputSampleRate(to).preGain(gain).build());
        var louder = new VoiceProcessor(voice.options().captureSampleRate(from).outputSampleRate(to).build());
        var random = new java.util.Random(7);
        var channels = voice.channels;
        var plain = new short[asked.frameSamples() * channels];
        var scaled = new short[plain.length];
        var far = new float[asked.renderFrameSamples()];
        var loudest = 0.0;
        for (var frame = 0; frame < 24; frame++) {
            for (var index = 0; index < plain.length; index++) {
                // each channel has a tone of its own, and a level; even, so that a half is a whole number too, and no step of 16 bits rounds differently
                var time = (frame * plain.length + index) / channels / (double) from;
                plain[index] = (short) (2 * Math.round((1000 + 700 * (index % channels)) * Math.sin(2 * Math.PI * (500 + 300 * (index
                        % channels)) * time) + 200 * random.nextGaussian()));
                scaled[index] = (short) Math.round(gain * plain[index]);
            }
            for (var index = 0; index < far.length; index++) {
                far[index] = (float) (0.05 * random.nextGaussian());
            }
            var outs = new double[2][asked.outputFrameSamples() * channels];
            for (var side = 0; side < 2; side++) {
                var processor = side == 0 ? asked : louder;
                var input = side == 0 ? plain : scaled;
                if (voice.gain == GainControl.ADAPTIVE_ANALOG || voice.gain == GainControl.MANAGED_ANALOG) {
                    processor.setAnalogLevel(128);
                }
                processor.processRender(far, 0);
                if (shorts) {
                    var out = new short[outs[side].length];
                    processor.processCapture(input, 0, out, 0);
                    for (var index = 0; index < out.length; index++) {
                        outs[side][index] = out[index] / 32_768.0;
                    }
                } else {
                    var floats = new float[input.length];
                    for (var index = 0; index < input.length; index++) {
                        floats[index] = side == 0 ? plain[index] / 32_768f : gain * (plain[index] / 32_768f);
                    }
                    var out = new float[outs[side].length];
                    processor.processCapture(floats, 0, out, 0);
                    for (var index = 0; index < out.length; index++) {
                        outs[side][index] = out[index];
                    }
                }
            }
            for (var index = 0; index < outs[0].length; index++) {
                loudest = Math.max(loudest, Math.abs(outs[1][index]));
                // a product with an odd factor is rounded, by a step of 16 bits at most
                if (Math.abs(outs[0][index] - outs[1][index]) > (gain == 2 || gain == 0.5f || gain == 4 ? 1e-6 : 3e-5)) {
                    return "channel " + index % channels + " of frame " + frame + " gives " + outs[0][index] + ", a louder sound "
                            + outs[1][index] + (shorts ? ", as 16-bit samples" : "");
                }
            }
        }
        return loudest > 1e-3 ? null : "nothing comes out, at most " + loudest;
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

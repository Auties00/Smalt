package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.harness.extremes.AnimationExtremesTest;
import com.github.auties00.smalt.harness.extremes.LengthExtremesTest;
import com.github.auties00.smalt.harness.extremes.MuxExtremesTest;
import com.github.auties00.smalt.harness.extremes.Timing;
import com.github.auties00.smalt.harness.extremes.WriteExtremesTest;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoEncoders;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What an application hands to a writer: pictures and sounds of any length and at any time, through the encoders, the
 * audio, video and animation writers. The rules are those of the check of extreme values, which has a table of times;
 * here they are any.
 */
final class WriterDomain {
    private static final List<String> KINDS = List.of("encode", "write", "length", "animate");

    private static final List<Codec> PICTURES = Arrays.stream(Codec.values()).filter(VideoEncoders::isSupported)
            .toList();

    private static final List<OutputContainer> SOUNDS = Arrays.stream(OutputContainer.values()).filter(container ->
            container.audioCodecs().stream().anyMatch(AudioEncoders::isSupported)).toList();

    static final Domain DOMAIN = new Domain("writer", List.of(
            new Field("kind", KINDS), new Field("container", names(Arrays.asList(OutputContainer.values()))),
            new Field("codec", names(Arrays.stream(Codec.values()).filter(codec -> VideoEncoders.isSupported(codec)
                    || AudioEncoders.isSupported(codec)).toList())),
            new Field("animation", AnimationExtremesTest.formats().stream().map(AnimationExtremesTest.Format::name)
                    .toList()),
            Field.of("realtime", "no", "yes"), Field.of("start.power", powers()), Field.upTo("start.add", 256),
            Field.of("gap.power", powers()), Field.upTo("gap.add", 256), Field.upTo("gap.place", Timing.FRAMES),
            Field.upTo("samples.high", 32), Field.upTo("samples.low", 256), Field.of("all", "no", "yes")),
            WriterDomain::settle, WriterDomain::run);

    private WriterDomain() {
        throw new AssertionError();
    }

    /** Zero, and the powers of two around which a field is full. */
    private static Object[] powers() {
        var powers = new ArrayList<Object>();
        powers.add("none");
        for (var bits = 0; bits <= 53; bits++) {
            powers.add("2^" + bits);
        }
        return powers.toArray();
    }

    /** A power of two and a little more or less: up to 127 more, or up to 128 less. */
    private static long value(Description description, String group) {
        var power = description.choice(group + ".power");
        return power == 0 ? 0 : Math.max(1, (1L << power - 1) + (byte) description.choice(group + ".add"));
    }

    private static Description settle(Description description) {
        var settled = description;
        var kind = settled.get("kind");
        for (var group : List.of("start", "gap")) {
            if (settled.plain(group + ".power")) {
                settled = settled.without(group + ".");
            }
        }
        if (!kind.equals("encode")) {
            settled = settled.with("realtime", 0);
        }
        if (kind.equals("length")) {
            settled = settled.without("start.").without("gap.").with("all", 0);
        } else {
            settled = settled.without("samples.");
        }
        if (kind.equals("animate")) {
            return settled.with("container", 0).with("codec", 0).without("start.").with("gap.place", 0);
        }
        settled = settled.with("animation", 0).with("all", 0);
        if (kind.equals("encode")) {
            return pick(settled.with("container", 0), "codec", PICTURES);
        }
        settled = pick(settled, "container", kind.equals("write") ? MuxExtremesTest.TIMED : SOUNDS);
        var container = OutputContainer.valueOf(settled.get("container"));
        return pick(settled, "codec", kind.equals("write") ? codecs(container) : sounds(container));
    }

    /** Replaces a value that is not among those there is room for by one that is. */
    private static Description pick(Description description, String field, List<? extends Enum<?>> possible) {
        return names(possible).contains(description.get(field)) ? description : description.with(field, possible.get(
                description.choice(field) % possible.size()).name());
    }

    private static List<String> names(List<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).toList();
    }

    private static List<Codec> codecs(OutputContainer container) {
        return container.videoCodecs().stream().filter(VideoEncoders::isSupported).toList();
    }

    private static List<Codec> sounds(OutputContainer container) {
        return container.audioCodecs().stream().filter(AudioEncoders::isSupported).toList();
    }

    /** Names a time as the cases of the check of extreme values do: a jump of more than ten seconds, or another. */
    static String jump(double seconds) {
        return seconds < 10 ? "frame" : seconds < 2147 ? "frame-1-min" : "frame-2^31";
    }

    private static void run(Description description, Trial trial) throws Exception {
        var start = value(description, "start");
        var gap = value(description, "gap");
        var timing = new Timing("described", start, gap, description.number("gap.place"));
        trial.trait(start != 0, "late");
        trial.trait(gap >= 1L << 31, "gap-31-bits");
        trial.trait(gap != 0 && gap < 1L << 31, "gap");
        switch (description.get("kind")) {
            case "encode" -> {
                var codec = Codec.valueOf(description.get("codec"));
                trial.step("encode", "none/" + Essence.name(codec), run -> WriteExtremesTest.encode(
                        new WriteExtremesTest.Encoded(codec, description.get("realtime").equals("yes"), timing), run));
            }
            case "write" -> {
                var container = OutputContainer.valueOf(description.get("container"));
                var codec = Codec.valueOf(description.get("codec"));
                trial.step("write-video", MuxExtremesTest.id(container) + "/" + Essence.name(codec), "extremes",
                        "write:" + MuxExtremesTest.id(container) + "/" + MuxExtremesTest.id(codec) + "/" + jump(gap
                        / 1e6), run ->
                        WriteExtremesTest.write(new WriteExtremesTest.Written(container, codec, timing), run));
            }
            case "length" -> {
                var container = OutputContainer.valueOf(description.get("container"));
                var codec = Codec.valueOf(description.get("codec"));
                var samples = 256 * description.number("samples.high") + description.number("samples.low");
                trial.trait(samples == 0, "empty");
                trial.trait(samples > 0 && samples < 1024, "short");
                trial.step("write-sound", MuxExtremesTest.id(container) + "/" + Essence.name(codec), "extremes",
                        "length:" + MuxExtremesTest.id(container) + "/" + MuxExtremesTest.id(codec) + "/" + samples, run ->
                        LengthExtremesTest.length(new LengthExtremesTest.Input(container, codec, samples), run));
            }
            default -> {
                var format = AnimationExtremesTest.formats().get(description.choice("animation"));
                trial.step("animate", format.name() + "/none", run -> AnimationExtremesTest.animate(
                        new AnimationExtremesTest.Input(format, description.get("all").equals("yes") ? gap : 200_000,
                                gap), run));
            }
        }
    }
}

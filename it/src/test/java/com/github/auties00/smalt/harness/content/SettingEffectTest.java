package com.github.auties00.smalt.harness.content;

import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.PictureJudge;
import com.github.auties00.smalt.testkit.harness.Samples16;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.video.VideoEncoders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** A setting does to the result what it says: each step of it shows, and in the right direction. */
@Tag("harness")
@Tag("harness-content")
@DisplayName("Content: the effect of a setting")
class SettingEffectTest {
    /** The ends of the scale and steps of it, none of them round for an encoder. */
    private static final List<Integer> QUALITIES = List.of(1, 7, 23, 41, 58, 76, 91, 100);

    @TestFactory
    @DisplayName("a higher quality gives a better picture and a larger file, at every step")
    Stream<DynamicTest> qualities() throws Exception {
        var cases = new ArrayList<Case<ImageFormat>>();
        for (var format : List.of(ImageFormat.JPEG, ImageFormat.WEBP, ImageFormat.JXL, ImageFormat.AVIF, ImageFormat.HEIC)) {
            cases.add(new Case<>(format.name().toLowerCase(Locale.ROOT), "quality", format));
        }
        return Check.of(SettingEffectTest.class).cases("setting", cases, (format, run) -> {
            var source = Samples16.of(ImageOps.toRgba(Streams.picture(256, 192, 3, 5)));
            var ladder = new ArrayList<double[]>();
            for (var quality : QUALITIES) {
                var file = Scratch.directory("content").resolve("quality-" + quality + "." + format.name().toLowerCase(Locale.ROOT)
                        .replace("jpeg", "jpg"));
                Files.write(file, Images.encode(source.picture(8), format, ImageEncoderOptions.ofQuality(quality)));
                var shown = PictureJudge.decode(run, file, format, 1, false, false, 256, 192).getFirst();
                ladder.add(new double[]{Files.size(file), shown.agrees(source)});
                Files.delete(file);
            }
            climbs(run, QUALITIES, ladder);
        });
    }

    /** States that both the size and the agreement grow from step to step, and that the scale spans something. */
    private static void climbs(CaseRun run, List<Integer> settings, List<double[]> ladder) {
        run.measure("ladder", ladder.stream().map(step -> List.of(step[0], step[1])).toList());
        for (var step = 1; step < ladder.size(); step++) {
            var from = ladder.get(step - 1);
            var to = ladder.get(step);
            run.expect("better", to[1] > from[1], "a setting of " + settings.get(step) + " agrees by " + to[1] + " dB, " + settings.get(
                    step - 1) + " by " + from[1]);
            run.expect("larger", to[0] > from[0], "a setting of " + settings.get(step) + " takes " + to[0] + " bytes, " + settings.get(
                    step - 1) + " takes " + from[0]);
        }
        run.expect("span", ladder.getLast()[1] - ladder.getFirst()[1] > 10, "the whole scale is worth "
                + (ladder.getLast()[1] - ladder.getFirst()[1]) + " dB");
    }

    /** The codecs whose encoder takes a bitrate. */
    private static boolean rated(Codec codec) {
        return List.of(Codec.AAC, Codec.MP3, Codec.OPUS, Codec.VORBIS, Codec.AC3, Codec.EAC3).contains(codec);
    }

    @TestFactory
    @DisplayName("a stream has the bitrate that was asked for")
    Stream<DynamicTest> rates() throws Exception {
        var cases = new ArrayList<Case<Codec>>();
        for (var codec : Codec.values()) {
            if (VideoEncoders.isSupported(codec) && codec != Codec.RAW_VIDEO || AudioEncoders.isSupported(codec) && rated(codec)) {
                cases.add(new Case<>(codec.name().toLowerCase(Locale.ROOT), "bitrate", codec));
            }
        }
        return Check.of(SettingEffectTest.class).cases("setting", cases, (codec, run) -> {
            var video = VideoEncoders.isSupported(codec);
            var asked = video ? List.of(300_000L, 611_000L, 1_200_000L, 2_500_000L) : List.of(64_000L, 96_000L, 128_000L, 192_000L);
            var found = new ArrayList<Double>();
            for (var rate : asked) {
                long bytes;
                double seconds;
                if (video) {
                    var stream = Streams.video(codec, 320, 240, 50, options -> options.bitrate(rate));
                    bytes = stream.packets().stream().mapToLong(packet -> packet.data().length).sum();
                    seconds = 2;
                } else {
                    var stream = Streams.audio(codec, ChannelLayout.STEREO, 48_000, 48_000 * 5, options -> options.bitrate((int) (long) rate));
                    bytes = stream.packets().stream().mapToLong(packet -> packet.data().length).sum();
                    seconds = 5;
                }
                found.add(bytes * 8 / seconds);
            }
            run.measure("rates", found);
            for (var step = 1; step < asked.size(); step++) {
                // each step is half as much again or more: a third of it has to arrive
                var wanted = (double) asked.get(step) / asked.get(step - 1);
                var got = found.get(step) / found.get(step - 1);
                run.expect("step", got > 1 + (wanted - 1) / 3, "from " + asked.get(step - 1) + " to " + asked.get(step) + " bits a second the "
                        + "stream grows " + got + " times, not " + wanted);
            }
            for (var step = 0; step < asked.size(); step++) {
                // two seconds are short for a rate control, which may also leave bits over: what that costs is for the quality check
                run.expect("rate", found.get(step) < asked.get(step) * 1.5, "asked for " + asked.get(step) + " bits a second, the stream has "
                        + Math.round(found.get(step)));
            }
        });
    }
}

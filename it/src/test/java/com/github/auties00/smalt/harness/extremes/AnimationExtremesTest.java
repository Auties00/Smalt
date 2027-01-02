package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Samples16;
import com.github.auties00.smalt.testkit.harness.PictureJudge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Animations whose frames last from a microsecond to thousands of years: every duration the writer takes is in the
 * file, to the unit the format counts in, and what it does not take it refuses at the call that passes it.
 */
@Tag("harness")
@Tag("harness-extremes")
@DisplayName("Extreme values: animation writers")
public class AnimationExtremesTest {
    private static final int SIZE = 64;

    /** More than a group of the reordering encoders. */
    private static final int FRAMES = 10;

    private static final long USUAL = 40_000;

    private static final long MINUTE = 60_000_000;

    private static final long UNSIGNED = 4_294_967_295L;

    /** Far more than what the APNG writer rounds to zero, in microseconds. */
    private static final long MILLISECOND = 1000;

    /** The duration from which ffmpeg's APNG reader, which counts in 10 us, overflows 32 bits. */
    private static final long OVERFLOW = 21_474_000_000L;

    /** A line of webpmux -info: number, width, height, alpha, x, y, duration. */
    private static final Pattern WEBP_FRAME = Pattern.compile("^\\s*\\d+:\\s+\\d+\\s+\\d+\\s+\\w+\\s+\\d+\\s+\\d+\\s+"
            + "(\\d+)", Pattern.MULTILINE);

    /**
     * A format and what it can store.
     *
     * @param name the name of the row
     * @param format the format
     * @param codec the codec of HEIC, or {@code null}
     * @param tick the unit of its durations in microseconds
     * @param shortest the shortest frame it stores, in microseconds
     * @param longest the longest frame it stores, in microseconds: Smalt has to take what the format takes
     */
    public record Format(String name, ImageFormat format, HeicCodec codec, long tick, long shortest, long longest) {
        AnimationWriter open(MediaSink sink) throws Exception {
            return codec == null ? Images.openAnimationWriter(format, SIZE, SIZE, sink) : HeicEncoder
                    .openAnimationWriter(SIZE, SIZE, HeicEncoderOptions.builder().codec(codec).build(), sink);
        }
    }

    /**
     * Durations of the frames.
     *
     * @param usual how long a frame lasts
     * @param middle how long the frame in the middle lasts
     */
    public record Input(Format format, long usual, long middle) {
        long lasts(int frame) {
            return frame == FRAMES / 2 ? middle : usual;
        }
    }

    /** {@return the formats of animations Smalt writes} */
    public static List<Format> formats() {
        return List.of(
                // 16 bits of hundredths of a second (GIF89a, 23.c.vi)
                new Format("gif", ImageFormat.GIF, null, 10_000, 0, 65_535 * 10_000L),
                // a fraction of 16-bit terms (PNG 3, 11.3.6.2 fcTL): its unit is worked out for each duration
                new Format("apng", ImageFormat.PNG, null, 1, 0, 65_535 * 1_000_000L),
                // 24 bits of milliseconds (RFC 9649 section 2.7.1.1)
                new Format("webp", ImageFormat.WEBP, null, 1000, 0, 16_777_215 * 1000L),
                // 32 bits of ticks, which Smalt makes milliseconds (ISO/IEC 18181-1, frame header)
                new Format("jxl", ImageFormat.JXL, null, 1000, 0, 4_294_967_295L * 1000),
                // 32 bits of the time scale (ISO/IEC 14496-12, 8.6.1.2), which Smalt makes microseconds; the times of
                // its samples increase strictly
                new Format("avif", ImageFormat.AVIF, null, 1, 1, UNSIGNED),
                new Format("heic-hevc", ImageFormat.HEIC, HeicCodec.HEVC, 1, 1, UNSIGNED),
                new Format("heic-avc", ImageFormat.HEIC, HeicCodec.AVC, 1, 1, UNSIGNED));
    }

    private static List<Case<Input>> inputs() {
        var cases = new ArrayList<Case<Input>>();
        for (var format : formats()) {
            for (var lasts : new long[]{0, 1, 16_667, 10 * MINUTE, 36 * MINUTE, 71 * MINUTE, 72 * MINUTE,
                    (1L << 31) - 1,
                    1L << 31, (1L << 32) - 1, 1L << 32, 1L << 33, 1L << 53, format.longest(), format.longest()
                    + 2 * format.tick()}) {
                for (var all : List.of(false, true)) {
                    var name = (all ? "all-" : "one-") + lasts + "us";
                    if (cases.stream().noneMatch(input -> input.format().equals(format.name()) && input.name().equals(
                            name))) {
                        cases.add(new Case<>(format.name(), name, new Input(format, all ? lasts : USUAL, lasts)));
                    }
                }
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a duration is stored as it is or refused at once")
    Stream<DynamicTest> animate() throws Exception {
        return Check.of(AnimationExtremesTest.class).cases("animate", inputs(), AnimationExtremesTest::animate);
    }

    /** States the rules for one animation. */
    public static void animate(Input input, CaseRun run) throws Exception {
        var format = input.format();
        var file = Scratch.directory("extremes").resolve("animation-" + format.name() + "-" + input.usual() + "-"
                + input.middle() + "." + format.format().name().toLowerCase(Locale.ROOT));
        Files.deleteIfExists(file);
        var accepted = new ArrayList<Long>();
        var refusal = false;
        try (var sink = new BoundedSink(file); var writer = format.open(sink)) {
            for (var frame = 0; frame < FRAMES; frame++) {
                var lasts = input.lasts(frame);
                try {
                    writer.write(ImageOps.toRgba(Streams.picture(SIZE, SIZE, frame, 7)), lasts);
                } catch (IllegalArgumentException | MediaException refused) {
                    run.measure("refused", frame + ": " + refused);
                    run.expect("refused.value", lasts > format.longest() || lasts < format.shortest(), "the format"
                            + " stores " + lasts + " us, up to " + format.longest() + ", and frame " + frame
                            + " is refused: " + refused);
                    refusal = true;
                    break;
                }
                accepted.add(lasts);
            }
            if (accepted.isEmpty()) {
                run.expect("refused", refusal, "nothing was refused and nothing written");
                return;
            }
            writer.finish();
            sink.finish();
        } catch (MediaException | RuntimeException failed) {
            run.expect(refusal ? "usable" : "finish", false, "after " + accepted.size() + " accepted frames: "
                    + failed);
            run.expect("empty-file", Files.exists(file) && Files.size(file) > 0, "the file is lost" + (refusal
                    ? " after a refused frame" : ""));
            return;
        }
        run.expect("empty-file", Files.size(file) > 0, "finish() leaves an empty file");
        compare(run, "smalt", format, accepted, smalt(file));
        // a delay of zero is no duration for ffmpeg's readers of GIF and APNG, which put the usual one there
        var shortest = format.format() == ImageFormat.GIF ? format.tick() : format.format() == ImageFormat.PNG
                ? MILLISECOND : 0;
        if (Collections.min(accepted) >= shortest && (format.format() != ImageFormat.PNG || Collections.max(accepted)
                < OVERFLOW)) {
            compare(run, "judge", format, accepted, judge(run, format, Collections.max(accepted), file));
        } else {
            run.measure("judge", "ffmpeg makes up a duration for this value");
        }
        content(run, format.format(), accepted.size(), file);
        Files.delete(file);
    }

    /** States that the file holds the pictures it was given, each in its place, and that Smalt reads what others read. */
    private static void content(CaseRun run, ImageFormat format, int count, Path file) throws Exception {
        List<Samples16> theirs;
        try {
            theirs = PictureJudge.decode(run, file, format, count, false, false, SIZE, SIZE);
        } catch (IOException | IllegalStateException refused) {
            run.expect("content.decodes", false, "no outside tool decodes every picture: " + refused.getMessage());
            return;
        }
        run.expect("content.count", theirs.size() == count, "the judge finds " + theirs.size() + " pictures, written " + count);
        if (theirs.size() != count) {
            // every one after the missing one would be named too
            return;
        }
        var sources = new ArrayList<Samples16>();
        for (var frame = 0; frame < count; frame++) {
            sources.add(Samples16.of(ImageOps.toRgba(Streams.picture(SIZE, SIZE, frame, 7))));
        }
        for (var frame = 0; frame < Math.min(count, theirs.size()); frame++) {
            var picture = theirs.get(frame);
            var nearest = Collections.max(sources, Comparator.comparingDouble(picture::agrees));
            run.expect("content.source", nearest == sources.get(frame), "picture " + frame + " is most like the one given as "
                    + sources.indexOf(nearest));
        }
        var ours = new ArrayList<Samples16>();
        try (var reader = Images.openAnimation(MediaSource.of(file))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                ours.add(Samples16.of(frame.picture()));
            }
        }
        run.expect("content.smalt-count", ours.size() == theirs.size(), "Smalt finds " + ours.size() + " pictures, the judge "
                + theirs.size());
        for (var frame = 0; frame < Math.min(ours.size(), theirs.size()); frame++) {
            // these store the pictures as they are; for the others 45 dB leaves room for the rounding of colors (PlainPictures)
            var exact = format == ImageFormat.GIF || format == ImageFormat.PNG;
            var difference = ours.get(frame).differs(theirs.get(frame), 0);
            var agrees = ours.get(frame).agrees(theirs.get(frame));
            run.expect("content.samples", exact ? difference == null : agrees >= 45, "picture " + frame + " agrees by " + agrees
                    + " dB: " + difference);
        }
    }

    private static List<Long> smalt(Path file) throws Exception {
        var durations = new ArrayList<Long>();
        try (var reader = Images.openAnimation(MediaSource.of(file))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                durations.add(frame.durationMicros());
            }
        }
        return durations;
    }

    /** Returns the durations, in microseconds, that a reader other than Smalt finds. */
    private static List<Long> judge(CaseRun run, Format format, long longest, Path file) throws Exception {
        if (format.format() == ImageFormat.WEBP) {
            // ffmpeg reads no animated WebP
            var text = new String(run.judge(Oracle.Tool.WEBPMUX, "-info", file.toString()), StandardCharsets.UTF_8);
            return WEBP_FRAME.matcher(text).results().map(line -> Long.parseLong(line.group(1)) * 1000).toList();
        }
        // the packets of JPEG XL are not its frames
        var durations = micros(Reader.ffprobe(run, file, "v", format.format() == ImageFormat.JXL ? "frame" : "packet"));
        if (durations.isEmpty() && format.format() == ImageFormat.JXL) {
            // an ffmpeg without libjxl, as the pinned one: the reference decoder writes an APNG, whose delays go up to 65 s
            Skip.when(longest > 65_535_000, "input:no-judge", "no tool here tells so long a duration of JPEG XL");
            var decoded = file.resolveSibling(file.getFileName() + ".apng");
            Files.deleteIfExists(decoded);
            run.ask(Oracle.Tool.DJXL, file.toString(), decoded.toString());
            durations = micros(Reader.ffprobe(run, decoded, "v", "packet"));
            Files.delete(decoded);
        }
        if (format.longest() == UNSIGNED && longest > Integer.MAX_VALUE) {
            // ffprobe takes a duration above 2^31 for a negative one and makes it 1; MP4Box does not
            durations = micros(Reader.mp4box(run, file));
        }
        return durations;
    }

    private static List<Long> micros(Reader.Times times) {
        if (times == null) {
            return List.of();
        }
        return times.times().stream().sorted(Comparator.comparing(Reader.Time::at)).map(time -> time.lasts() == null
                ? -1 : time.lasts().divide(BigDecimal.valueOf(1000), RoundingMode.HALF_UP).longValue()).toList();
    }

    private static void compare(CaseRun run, String reader, Format format, List<Long> written, List<Long> read) {
        var missing = written.size() - read.size();
        var brief = written.stream().filter(lasts -> lasts < format.tick()).count();
        run.expect(reader + ".count", missing == 0, read.size() + " frames, written " + written.size() + ": " + missing
                + " missing, " + brief + " under the unit of the format");
        if (read.size() != written.size()) {
            return;
        }
        // the writers round the times at which frames end, so that nothing accumulates: the ends are compared
        var expected = 0L;
        var found = 0L;
        var rounded = 0L;
        for (var index = 0; index < written.size(); index++) {
            expected += written.get(index);
            found += read.get(index);
            rounded += Math.round(written.get(index) / 1000.0) * 1000;
            // APNG: the closest fraction whose terms fit 16 bits is off by less than a unit of the larger term
            var unit = format.format() == ImageFormat.PNG ? Math.max(16, Collections.max(written) / 65_535 + 1)
                    : format.tick() == 1 ? 0 : format.tick();
            // and ffmpeg counts it in 10 us, rounding each frame down
            var counted = reader.equals("judge") && format.format() == ImageFormat.PNG ? 10 * (index + 1) : 0;
            if (Math.abs(found - expected) > unit + counted) {
                run.expect(reader + ".duration", false, "frame " + index + " ends after " + found + " us, written "
                        + expected + (found == rounded ? ", each rounded to a millisecond" : ""));
                break;
            }
        }
    }
}

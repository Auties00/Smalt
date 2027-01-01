package com.github.auties00.smalt.harness.ways;

import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeInput;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What is heard together with a picture is still heard together with it after a transcode, whichever of the two is
 * coded again. The sources, made by ffmpeg, show a white picture and sound a short tone at the same moments; ffprobe and
 * ffmpeg say when both come in the result. ffmpeg does each operation too, and its result stands beside that of Smalt.
 * Not told are what stays below 2.5 ms, up to 1 ms that is missing at the end of a sound whose gap is filled, and a copied
 * sound that begins up to two packets, 20 ms, before or after the start asked for.
 */
@Tag("harness")
@Tag("harness-ways")
@DisplayName("Sound and pictures stay together through a transcode")
public class SyncTest {
    /** The moments of the white pictures and of the tones, in pictures of 40 ms. */
    private static final List<Integer> MOMENTS = List.of(19, 44, 69);

    /** The rate of the sound. */
    private static final int RATE = 48_000;

    /** Sources have times in milliseconds, and so has Matroska: a tick on each side, and some samples. */
    private static final double TOLERANCE = 0.0025;

    /** The pictures of a source, before some are left out at its start. */
    private static final int PICTURES = 90;

    /** The greys that the pictures have in turn, so that a lost, a repeated and a wrong one are told. */
    private static final int CYCLE = 13;

    /** How many samples of a sound may be next to silence in a row. */
    private static final int NEAR = 32;

    /** A packet of the sound, in seconds. */
    private static final double PACKET = 0.01;

    /** What a time in milliseconds may be off by at both ends of a packet. */
    private static final double ROUNDED = 0.0011;

    /** How the two begin and go on. */
    enum Shape {
        /** Both from the start. */
        EVEN("", "", 3.6),
        /** The sound begins after half a second. */
        SOUND_LATE("", ",atrim=start=0.5", 3.1),
        /** The pictures begin after 0.4 s. */
        PICTURES_LATE(",trim=start=0.4", "", 3.6),
        /** No sound is in the file from 1.0 to 1.5 s, while the times go on. */
        SOUND_GAP("", "", 3.1);

        private final String pictures;
        private final String sound;
        private final double seconds;

        Shape(String pictures, String sound, double seconds) {
            this.seconds = seconds;
            this.pictures = pictures;
            this.sound = sound;
        }
    }

    /** What is coded again. */
    enum Coded {
        NOTHING, SOUND, PICTURES, BOTH;

        private boolean sound() {
            return this == SOUND || this == BOTH;
        }

        private boolean pictures() {
            return this == PICTURES || this == BOTH;
        }
    }

    /** What else is asked for: nothing, to begin at 1.0 s, or the source twice in a row. */
    enum Cut { WHOLE, TRIMMED, JOINED }

    /** One transcode; the sound is FLAC or, with {@code pcm}, PCM, before and after. */
    record Job(OutputContainer source, Shape shape, Coded coded, Cut cut, OutputContainer target, boolean pcm) {
    }

    @TestFactory
    @DisplayName("late sound, late pictures and gaps, trimmed and joined")
    Stream<DynamicTest> transcodes() throws Exception {
        return Check.of(SyncTest.class).cases("transcode-sync", cases(), (job, run) -> judge(run, job));
    }

    static List<Case<Job>> cases() {
        var cases = new ArrayList<Case<Job>>();
        for (var source : List.of(OutputContainer.MATROSKA, OutputContainer.MP4)) {
            for (var shape : Shape.values()) {
                for (var cut : Cut.values()) {
                    for (var coded : Coded.values()) {
                        for (var pcm : List.of(false, true)) {
                            // PCM where a sound does not simply run from the start
                            if (!pcm || source == OutputContainer.MATROSKA && shape.seconds < 3.6) {
                                cases.add(new Case<>(id(source) + "/h264+" + (pcm ? "pcm" : "flac"), id(shape) + "."
                                        + id(cut) + "." + id(coded) + "-coded", new Job(source, shape, coded, cut,
                                        source == OutputContainer.MP4 ? OutputContainer.MATROSKA : OutputContainer.MP4,
                                        pcm)));
                            }
                        }
                    }
                }
            }
        }
        return cases;
    }

    private static String id(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * What one file shows and sounds.
     *
     * @param apart how much later than its white picture each tone comes, counted from the last
     * @param seconds how much sound the file holds, without its gaps
     * @param first when the first tone comes
     * @param shown the number of each picture by its grey, {@link #CYCLE} for a white one
     * @param times when each picture is shown
     * @param breaks how much later or earlier than the end of the packet before it a packet of sound begins, where that is
     *     more than its time is rounded by
     * @param sound the samples
     */
    record Heard(int pictures, int tones, List<Double> apart, double seconds, double first, List<Integer> shown, List<Double> times,
                 List<Double> breaks, float[] sound) {
        @Override
        public String toString() {
            return apart.stream().map(seconds -> Math.round(seconds * 1000) + " ms").collect(Collectors.joining(", "))
                    + (pictures == tones ? "" : " (" + pictures + " white pictures, " + tones + " tones)")
                    + String.format(Locale.ROOT, ", %.3f s of sound, the first tone at %.4f s", seconds, first);
        }
    }

    /** What Smalt and ffmpeg make of one source. */
    private record Results(Heard source, Heard ours, String theirs) {
        @Override
        public String toString() {
            return ours + "; in ffmpeg's result by " + theirs;
        }
    }

    private static void judge(CaseRun run, Job job) throws Exception {
        var results = results(job);
        var got = results.ours();
        run.measure("ffmpeg", results.theirs());
        run.measure("smalt", got.toString());
        run.checked("ffprobe");
        var least = switch (job.cut()) {
            case WHOLE -> 3;
            case TRIMMED -> 2;
            case JOINED -> 6;
        };
        // pictures that are copied into Matroska begin with their last key picture before the start, 0.4 s, for want of an edit
        var early = job.cut() == Cut.TRIMMED && job.shape() == Shape.PICTURES_LATE && !job.coded().pictures()
                && job.target() == OutputContainer.MATROSKA;
        run.expect("moments", got.tones() == least && got.pictures() == least + (early ? 1 : 0), got.pictures()
                + " white pictures and " + got.tones() + " tones, not " + least);
        // the first tone is 0.76 s behind the start of the whole file and of what begins at 1.0 s; a copy begins with a packet
        var packets = job.cut() == Cut.TRIMMED && !job.coded().sound() ? 2 * PACKET : 0;
        var late = got.first() - (early ? 1.36 : 0.76);
        run.expect("start", late >= -TOLERANCE && late <= TOLERANCE + packets, String.format(Locale.ROOT, "the first tone comes at"
                + " %.4f s, %.1f ms later than it should", got.first(), late * 1000));
        // what is copied has as much sound as the source, and what is coded again may have silence where it had none
        var whole = job.cut() == Cut.TRIMMED ? job.shape() == Shape.SOUND_GAP ? 2.1 : 2.6 : job.shape().seconds * (job.cut()
                == Cut.JOINED ? 2 : 1);
        var gaps = job.coded().sound() && (job.shape() == Shape.SOUND_GAP || job.shape() == Shape.SOUND_LATE) ? job.cut()
                == Cut.JOINED ? 2 : 1 : 0;
        var more = got.seconds() - whole;
        // a copy that begins with a packet has as much more sound as its first tone comes later; behind a key picture that comes
        // earlier it is one packet
        var before = packets == 0 ? 0 : early ? PACKET : late;
        run.expect("length", java.util.stream.IntStream.rangeClosed(0, gaps).anyMatch(gap -> Math.abs(more - gap * 0.5 - before)
                <= TOLERANCE), String.format(Locale.ROOT, "%.4f s of sound, %.1f ms more than %.1f s", got.seconds(), more * 1000,
                whole));
        shown(run, job, got, early);
        sounds(run, job, results.source().sound(), got.sound(), (int) Math.round(RATE * results.source().breaks().stream()
                .filter(apart -> apart > 0.1).findFirst().orElse(0.5)));
        // a gap of the source, or before a late sound that comes behind another
        var parts = job.cut() == Cut.JOINED ? 2 : 1;
        var holes = job.coded().sound() ? 0 : job.shape() == Shape.SOUND_GAP ? parts : job.shape() == Shape.SOUND_LATE ? parts - 1 : 0;
        run.expect("packets", got.breaks().size() <= holes && got.breaks().stream().allMatch(apart -> Math.abs(apart - 0.5)
                <= TOLERANCE), "packets of the sound begin " + got.breaks().stream().map(apart -> Math.round(apart * 1000)
                + " ms").collect(Collectors.joining(", ")) + " after the end of the one before, expected " + holes + " gaps");
        run.expect("together", got.apart().stream().allMatch(seconds -> Math.abs(seconds) <= TOLERANCE),
                "the tones come after their pictures by " + results);
    }

    /** States that every picture is shown that was asked for, no other, each once, in its order and at its distance. */
    private static void shown(CaseRun run, Job job, Heard got, boolean early) {
        var begins = job.shape() == Shape.PICTURES_LATE ? 10 : 0;
        var numbers = java.util.stream.IntStream.range(job.cut() == Cut.TRIMMED && !early ? 25 : begins, PICTURES).boxed().toList();
        var right = numbers.stream().map(number -> MOMENTS.contains(number) ? CYCLE : number % CYCLE).toList();
        var all = new ArrayList<>(right);
        if (job.cut() == Cut.JOINED) {
            all.addAll(right);
        }
        var same = 0;
        while (same < Math.min(all.size(), got.shown().size()) && all.get(same).equals(got.shown().get(same))) {
            same++;
        }
        run.expect("pictures", all.equals(got.shown()), got.shown().size() + " pictures are shown, expected " + all.size()
                + ", the first " + same + " are the right ones");
        var worst = 0.0;
        for (var index = 1; index < got.times().size(); index++) {
            // where a file begins behind another its first picture may come later
            if (index % right.size() != 0) {
                worst = Math.max(worst, Math.abs(got.times().get(index) - got.times().get(index - 1) - 0.04));
            }
        }
        run.expect("distances", worst <= TOLERANCE, String.format(Locale.ROOT, "two pictures are %.1f ms nearer or farther than"
                + " 40 ms", worst * 1000));
    }

    /** States that the sound is that of the source to a step of 16 bits, from the start asked for to the end. */
    private static void sounds(CaseRun run, Job job, float[] was, float[] is, int gap) {
        var begins = job.cut() != Cut.TRIMMED ? 0 : job.shape() == Shape.SOUND_LATE ? RATE / 2 : RATE;
        var packet = job.cut() == Cut.TRIMMED && !job.coded().sound() ? (int) Math.round(PACKET * RATE) : 0;
        var parts = job.cut() == Cut.JOINED ? 2 : 1;
        // where a copy begins, which has whole packets
        var from = begins;
        var most = -1;
        for (var other = begins - 2 * packet; other <= begins + packet; other++) {
            var same = same(was, other, is, parts, gap);
            if (same > most) {
                most = same;
                from = other;
            }
        }
        var length = (was.length - from) * parts;
        run.expect("sound", most == length, is.length + " samples are heard, expected " + length + (job.coded().sound()
                ? ", but for silence in a gap" : "") + ", the first " + most + " are the right ones");
    }

    /** How many samples are the same from one place of a sound on, once or twice, but for the silence in a gap. */
    private static int same(float[] was, int from, float[] is, int parts, int gap) {
        var length = was.length - from;
        var at = 0;
        var filled = false;
        for (var index = 0; index < length * parts; index++, at++) {
            if (at < is.length && near(was[from + index % length], is[at])) {
                continue;
            }
            // the first samples of the silence may be as near to the sound as rounding
            var silent = -1;
            var back = -1;
            while (silent < 0 && back < Math.min(NEAR, index)) {
                back++;
                silent = filled(was, from, length, index - back, is, at - back, parts, gap);
            }
            if (silent < 0) {
                // the time behind a gap is rounded, and what the silence is too long by is missing where the sound ends or
                // the next one begins
                var lost = filled ? lost(was, from, length, index, is, at, parts) : 0;
                if (lost == 0) {
                    return index;
                }
                filled = false;
                index += lost - 1;
                at--;
                continue;
            }
            filled = true;
            // both go on by one behind this
            at += silent - back - 1;
            index -= back + 1;
        }
        return at == is.length ? length * parts : length * parts - 1;
    }

    /** How many samples, up to 1 ms, are missing from a place on at the end of a sound or at its start, or 0. */
    private static int lost(float[] was, int from, int length, int index, float[] is, int at, int parts) {
        var most = RATE / 1000;
        for (var lost = 1; lost <= most; lost++) {
            var on = index + lost;
            if (index % length != 0 && on % length != 0) {
                continue;
            }
            var next = 0;
            while (next < 2 * NEAR && on + next < length * parts && at + next < is.length
                    && near(was[from + (on + next) % length], is[at + next])) {
                next++;
            }
            if (next == 2 * NEAR || on == length * parts && at == is.length) {
                return lost;
            }
        }
        return 0;
    }

    /** How long the silence of a gap lies in a sound before a place, or -1; the times of a file are rounded to 1 ms. */
    private static int filled(float[] was, int from, int length, int index, float[] is, int at, int parts, int gap) {
        var zeros = 0;
        while (at + zeros < is.length && is[at + zeros] == 0) {
            zeros++;
        }
        for (var silent = gap - RATE / 1000; silent <= Math.min(zeros, gap + RATE / 1000); silent++) {
            var next = 0;
            while (next < 2 * NEAR && index + next < length * parts && at + silent + next < is.length
                    && near(was[from + (index + next) % length], is[at + silent + next])) {
                next++;
            }
            if (next == 2 * NEAR) {
                return silent;
            }
        }
        return -1;
    }

    private static boolean near(float one, float other) {
        return Math.abs(one - other) <= 1.01 / 32768;
    }

    /** Does one transcode and returns by how much the tones come after their pictures, in ffmpeg's result too. */
    static String compare(Job job) throws Exception {
        return results(job).toString();
    }

    private static Results results(Job job) throws Exception {
        var folder = Files.createTempDirectory("sync");
        try {
            var source = source(folder, job);
            var made = heard(source);
            // the source itself has to be what this check is about
            if (made.tones() != MOMENTS.size() || made.pictures() != MOMENTS.size() || made.apart().stream().anyMatch(
                    seconds -> Math.abs(seconds) > TOLERANCE) || Math.abs(made.seconds() - job.shape().seconds) > 0.05) {
                throw new IllegalStateException("ffmpeg made a source whose tones come " + made + " after its pictures");
            }
            var ours = folder.resolve("ours." + job.target().extension());
            transcode(source, ours, job);
            return new Results(made, heard(ours), theirs(folder, source, folder.resolve("theirs." + job.target().extension()), job));
        } finally {
            try (var files = Files.list(folder)) {
                for (var file : files.toList()) {
                    Files.delete(file);
                }
            }
            Files.delete(folder);
        }
    }

    private static Path source(Path folder, Job job) throws Exception {
        var file = folder.resolve("source." + job.source().extension());
        var white = MOMENTS.stream().map(moment -> "eq(n," + moment + ")").collect(Collectors.joining("+"));
        var tones = MOMENTS.stream().map(moment -> "between(t," + moment * 0.04 + "," + (moment * 0.04 + 0.1) + ")")
                .collect(Collectors.joining("+"));
        // -copyts, or ffmpeg moves the start of each to zero
        ffmpeg("-copyts", "-f", "lavfi", "-i", "color=black:s=64x64:r=25:d=3.6,format=yuv420p,geq=lum='16+7*mod(N," + CYCLE + ")':cb=128:cr=128,drawbox=color=white:t=fill:"
                + "enable='" + white + "'" + job.shape().pictures, "-f", "lavfi", "-i", "aevalsrc='0.5*sin(2*PI*1000*t+0.5)*(" + tones + ")+0.005*sin(2*PI*(100+150*t)*t)':s=" + RATE
                + ":d=3.6" + job.shape().sound, "-c:v", "libx264", "-g", "25", "-sc_threshold", "0", "-bf", "2", "-pix_fmt", "yuv420p", "-c:a",
                job.pcm() ? "pcm_s16le" : "flac", "-frame_size", "480", "-strict", "-2", "-bsf:a", job.shape()
                == Shape.SOUND_GAP ? "noise=amount=0:drop='gte(pts*tb,0.999)*lt(pts*tb,1.499)'" : "null",
                "-fps_mode", "passthrough", file.toString());
        return file;
    }

    private static void transcode(Path source, Path file, Job job) throws Exception {
        var options = TranscodeOptions.builder().container(job.target()).noSubtitles()
                .audio(job.coded().sound() ? AudioTranscodeOptions.encode(job.pcm() ? Codec.PCM_S16LE
                        : Codec.FLAC) : AudioTranscodeOptions.copy())
                .video(job.coded().pictures() ? VideoTranscodeOptions.encode(Codec.H264) : VideoTranscodeOptions.copy());
        if (job.cut() == Cut.TRIMMED) {
            options.start(1_000_000);
        }
        try (var first = MediaSource.of(source); var second = MediaSource.of(source); var sink = MediaSink.of(file)) {
            Transcoder.transcode(List.of(job.cut() == Cut.JOINED ? TranscodeInput.concat(List.of(first, second))
                    : TranscodeInput.of(first)), sink, options.build());
        }
    }

    /** What ffmpeg makes of the same, or why it makes nothing. */
    private static String theirs(Path folder, Path source, Path file, Job job) throws Exception {
        var arguments = new ArrayList<String>();
        if (job.cut() == Cut.TRIMMED) {
            arguments.addAll(List.of("-ss", "1"));
        }
        if (job.cut() == Cut.JOINED) {
            var list = folder.resolve("list.txt");
            Files.writeString(list, ("file '" + source.getFileName() + "'\n").repeat(2));
            arguments.addAll(List.of("-f", "concat", "-safe", "0", "-i", list.toString()));
        } else {
            arguments.addAll(List.of("-i", source.toString()));
        }
        arguments.addAll(List.of("-map", "0:v", "-map", "0:a", "-fps_mode", "passthrough", "-c:v", job.coded().pictures()
                ? "libx264" : "copy", "-c:a", !job.coded().sound() ? "copy" : job.pcm() ? "pcm_s16le" : "flac",
                "-strict", "-2", file.toString()));
        try {
            ffmpeg(arguments.toArray(String[]::new));
            return heard(file).toString();
        } catch (IllegalStateException failure) {
            return "nothing, " + failure.getMessage().lines().findFirst().orElse("");
        }
    }

    private static byte[] ffmpeg(String... arguments) throws Exception {
        var all = new ArrayList<>(List.of("-v", "error", "-y"));
        all.addAll(Arrays.asList(arguments));
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), all);
    }

    /** Reads when a file shows its white pictures and sounds its tones. */
    static Heard heard(Path file) throws Exception {
        var white = new ArrayList<Double>();
        var light = ffmpeg("-i", file.toString(), "-map", "0:v:0", "-fps_mode", "passthrough", "-vf", "scale=1:1,format=gray",
                "-f", "rawvideo", "-");
        var times = times(file, "v:0");
        var shown = new ArrayList<Integer>();
        for (var index = 0; index < Math.min(light.length, times.size()); index++) {
            // the grey runs from 0, the video from 16 to 235
            shown.add((light[index] & 0xFF) > 128 ? CYCLE : (int) Math.round((light[index] & 0xFF) * 219 / 255.0 / 7));
            if ((light[index] & 0xFF) > 128) {
                white.add(times.get(index)[0]);
            }
        }
        // with several threads ffmpeg leaves out another packet of FLAC than the one that an edit cuts
        var bytes = ByteBuffer.wrap(ffmpeg("-threads", "1", "-i", file.toString(), "-map", "0:a:0", "-ac", "1", "-f", "f32le", "-"))
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        var sound = new float[bytes.remaining()];
        bytes.get(sound);
        var tones = new ArrayList<Double>();
        var quiet = RATE;
        var at = 0;
        var breaks = new ArrayList<Double>();
        var end = Double.NaN;
        for (var block : times(file, "a:0")) {
            if (Math.abs(block[0] - end) > ROUNDED) {
                breaks.add(block[0] - end);
            }
            end = block[0] + block[1] / RATE;
            for (var index = 0; index < block[1] && at < sound.length; index++, at++) {
                if (Math.abs(sound[at]) < 0.01f) {
                    quiet++;
                    continue;
                }
                if (quiet > RATE / 50) {
                    tones.add(block[0] + (double) index / RATE);
                }
                quiet = 0;
            }
        }
        var apart = new ArrayList<Double>();
        for (var back = Math.min(white.size(), tones.size()); back > 0; back--) {
            apart.add(tones.get(tones.size() - back) - white.get(white.size() - back));
        }
        return new Heard(white.size(), tones.size(), apart, (double) sound.length / RATE, tones.isEmpty() ? -1 : tones.getFirst(), shown,
                times.subList(0, shown.size()).stream().map(time -> time[0]).toList(), breaks, sound);
    }

    /** The time of every frame of a stream, and how many samples it has. */
    private static List<double[]> times(Path file, String stream) throws Exception {
        var answer = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", stream, "-show_entries", "frame=pts_time,nb_samples", "-of", "json", file.toString())),
                StandardCharsets.UTF_8);
        var times = new ArrayList<double[]>();
        for (var frame : Json.list(Json.parse(answer), "frames")) {
            times.add(new double[]{Double.parseDouble(String.valueOf(Json.at(frame, "pts_time"))), Json.at(frame, "nb_samples")
                    == null ? 0 : Double.parseDouble(Json.at(frame, "nb_samples").toString())});
        }
        return times;
    }
}

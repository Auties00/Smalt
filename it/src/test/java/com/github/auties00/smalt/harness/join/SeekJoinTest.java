package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.structured.Starts;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.StrictStreams;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoReader;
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
import java.util.stream.Stream;

/**
 * Seeks in files whose key frames, recovery points and pre-rolls fall between the targets: from a file, from a stream
 * of known length and from one of unknown length, both read once.
 */
@Tag("harness")
@Tag("harness-join")
@DisplayName("Start anywhere, lose anything: seeks in containers")
public class SeekJoinTest {
    // The frames compared after a seek: more than a group of pictures of these files.
    private static final int FRAMES = 15;

    // See AudioJoinTest: the error Smalt may have beside that of ffmpeg where the codec only converges.
    private static final double MARGIN = 2;

    private static final double FLOOR = 0x1p-16;

    /** What Opus and AMR may lack of their state a preroll after a seek, as a share of the energy: 60 dB below it. */
    private static final double SETTLING = 1e-6;

    private static final String SIGNAL = "aevalsrc=0.25*sin(2*PI*440*t)+0.15*sin(2*PI*3100*t)*gt(mod(t\\,0.37)\\,0.3)"
            + "+0.05*random(1):s=%d:d=12";

    // Where the bytes come from.
    private enum Origin {
        FILE, SIZED, ONE_WAY;

        MediaSource open(Path file, byte[] bytes) throws Exception {
            return switch (this) {
                case FILE -> MediaSource.of(file);
                case SIZED -> StrictStreams.of(bytes, true);
                case ONE_WAY -> StrictStreams.of(bytes, false);
            };
        }

        String id() {
            return switch (this) {
                case FILE -> "file";
                case SIZED -> "sized";
                case ONE_WAY -> "one-way";
            };
        }
    }

    // A file, and whether its samples are defined to the bit after a seek (audio) or judged by ffmpeg (video).
    private record Media(Recipe recipe, boolean exact) {
    }

    // One reader, whatever it reads: what a seek and the reads after it give, against playing through.
    private interface Reader extends AutoCloseable {
        boolean isSeekable();

        void seek(long micros) throws Exception;

        // Reads on for a bounded stretch, or a unit only, and returns why that is wrong or null.
        String wrong(long micros) throws Exception;

        // Reads one unit.
        boolean read() throws Exception;

        // Reads on to the end after wrong(micros), and returns why it does not end where playing through does, or null.
        default String end(long micros) throws Exception {
            return null;
        }

        // Whether the file begins later or earlier than at time zero, so that a seek can count from the wrong one.
        default boolean late() {
            return false;
        }

        // After a stretch that wrong(micros) found right: why it is that of another time, or null.
        default String elsewhere() {
            return null;
        }
    }

    @FunctionalInterface
    private interface Opener {
        Reader open(MediaSource source) throws Exception;
    }

    @TestFactory
    @DisplayName("video: the frames after a seek are those of playing through")
    Stream<DynamicTest> video() throws Exception {
        return Check.of(SeekJoinTest.class).cases("video-seek", videos(), (media, run) ->
                video(run, Corpus.file(media.recipe()), media.exact()));
    }

    /**
     * States that the frames after a seek are those of playing through.
     *
     * @param run the run
     * @param file the file
     * @param judged whether ffmpeg has to show the same samples
     */
    public static void video(CaseRun run, Path file, boolean judged) throws Exception {
        var linear = new ArrayList<Shown>();
        try (var reader = VideoReader.open(MediaSource.of(file), options())) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                linear.add(shown(reader, frame));
            }
        }
        var theirs = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:v:0",
                "-fps_mode", "passthrough", "-f", "framehash", "-hash", "md5", "-"), StandardCharsets.UTF_8).lines()
                .filter(line -> !line.startsWith("#")).map(line -> line.split(",")[5].strip()).toList();
        var ours = linear.stream().map(Shown::hash).toList();
        // the samples of refreshed HEVC slices are those of HM (video-late), which ffmpeg filters wrongly
        run.expect("linear", judged ? ours.equals(theirs) : ours.size() == theirs.size(),
                "playing through gives " + ours.size() + " frames, ffmpeg " + theirs.size()
                        + (ours.size() == theirs.size() ? " with other samples" : ""));
        var targets = new ArrayList<Long>();
        targets.add(0L);
        for (var i = 1; i < linear.size() - 1; i += 3) {
            targets.add(linear.get(i).micros() + 1);
        }
        targets.add(linear.getLast().micros() + 1);
        seeks(run, file, targets, source -> new Reader() {
            private final VideoReader reader = VideoReader.open(source, options());

            @Override
            public boolean isSeekable() {
                return reader.isSeekable();
            }

            @Override
            public void seek(long micros) throws Exception {
                reader.seek(micros);
            }

            @Override
            public String wrong(long micros) throws Exception {
                var index = 0;
                while (index + 1 < linear.size() && linear.get(index + 1).micros() <= micros) {
                    index++;
                }
                for (var i = index; i < Math.min(linear.size(), index + FRAMES); i++) {
                    var frame = reader.read();
                    if (frame == null) {
                        return "the end instead of frame " + i + ", with " + (linear.size() - 1 - i) + " behind it";
                    }
                    var shown = shown(reader, frame);
                    if (!shown.equals(linear.get(i))) {
                        var place = i;
                        var other = linear.stream().filter(shown::equals).findFirst();
                        return "frame " + place + " is " + (other.isPresent() ? "frame " + linear.indexOf(
                                other.get()) : (shown.micros() == linear.get(i).micros() ? "wrong" : "at "
                                + shown.micros() + " us") + (shown.damaged() ? " and marked" : " and not marked"));
                    }
                }
                return null;
            }

            @Override
            public boolean read() throws Exception {
                return reader.read() != null;
            }

            @Override
            public void close() {
                reader.close();
            }
        });
    }

    private record Shown(long micros, String hash, boolean damaged) {
    }

    private static Shown shown(VideoReader reader, VideoFrame frame) throws Exception {
        return new Shown(reader.track().timeBase().toMicros(frame.pts()), Decoded.hash(frame.picture()),
                frame.damaged());
    }

    private static VideoDecoderOptions options() {
        return VideoDecoderOptions.builder().highBitDepth(true).threads(1).build();
    }

    @TestFactory
    @DisplayName("audio: the samples after a seek are those of playing through")
    Stream<DynamicTest> audio() throws Exception {
        return Check.of(SeekJoinTest.class).cases("audio-seek", audios(), (media, run) ->
                audio(run, Corpus.file(media.recipe()), media.exact()));
    }

    /**
     * States that the samples after a seek are those of playing through.
     *
     * @param run the run
     * @param file the file
     * @param exact whether the codec defines them to the bit
     */
    public static void audio(CaseRun run, Path file, boolean exact) throws Exception {
        audio(run, file, file, exact);
    }

    /**
     * States the same of a file that ffmpeg does not know. A seek counts from time zero of the file (AudioReader.seek), so the
     * sample that belongs to a time is found with the time at which the sound begins, which ffprobe says.
     *
     * @param known a file of the same packets that ffmpeg reads
     */
    public static void audio(CaseRun run, Path file, Path known, boolean exact) throws Exception {
        float[][] linear;
        int rate;
        boolean settles;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            linear = drain(reader, Integer.MAX_VALUE);
            rate = reader.sampleRate();
            // a seek in samples that were decoded before says nothing of how a decoder comes to its state
            settles = List.of(Codec.OPUS, Codec.AMR_NB, Codec.AMR_WB).contains(reader.track().codec()) || !exact && !known.equals(file)
                    && known.toString().endsWith(".wav");
        }
        var channels = linear.length;
        var start = Starts.sound(run, file);
        // where the times are so coarse that the start may as well be zero it is
        var late = start == null || Math.abs(start[0]) <= start[1] ? 0 : start[0];
        // a start that is rounded to the ticks of the file leaves that many samples open, the same for every seek
        var open = late == 0 ? 0 : start[1] * rate <= 1 + 1e-6 ? 1 : (int) Math.ceil(start[1] * rate) + 1;
        run.measure("begins.us", Math.round(late * 1e6));
        var found = new ArrayList<Integer>();
        var theirs = decode(run, known, channels, PlainSound.edit(known, rate));
        // containers and decoders trim the ends in their own ways, by less than a tenth of a second
        run.expect("linear", Math.abs(theirs[0].length - linear[0].length) < rate / 10, "playing through gives "
                + linear[0].length + " samples, ffmpeg " + theirs[0].length);
        var seconds = (double) linear[0].length / rate;
        var targets = new ArrayList<Long>();
        targets.add(0L);
        for (var part = 1; part <= 8; part++) {
            // off the grid of every frame length
            targets.add(Math.round(seconds * part / 9 * 1e6) + 137);
        }
        targets.add(Math.max(0, Math.round((seconds - 0.3) * 1e6)));
        // ffmpeg seeks by the pictures of a file that has some, and then loses nothing at the start of the sound
        // bare packets are alone already
        var alone = exact || !known.equals(file) ? known : alone(known);
        var allowed = new double[targets.size()];
        for (var i = 0; !exact && i < allowed.length; i++) {
            var input = new ArrayList<>(PlainSound.edit(alone, rate));
            input.addAll(List.of("-ss", targets.get(i) + "us"));
            var sought = decode(run, alone, channels, input);
            var length = Math.min(sought[0].length, theirs[0].length);
            var window = Math.min(rate, length);
            var signal = error(theirs, theirs[0].length - length, new float[channels][window], 0, window);
            // where ffmpeg is lost after its own seek it is no measure: half the signal at most
            allowed[i] = Math.min(signal / 4, MARGIN * error(sought, sought[0].length - length, theirs,
                    theirs[0].length - length, window)) + FLOOR * FLOOR;
            if (settles) {
                // these reach their state by and by (AudioReader.seek): where ffmpeg decodes from the start of a file, its
                // error is none, which says nothing about theirs
                allowed[i] = Math.max(allowed[i], signal * SETTLING);
            }
        }
        seeks(run, file, targets, source -> new Reader() {
            private final AudioReader reader = AudioReader.open(source);

            @Override
            public boolean isSeekable() {
                return reader.isSeekable();
            }

            @Override
            public void seek(long micros) throws Exception {
                reader.seek(Math.round(late * 1e6) + micros);
            }

            private int played;
            private String elsewhere;

            @Override
            public boolean late() {
                return late != 0;
            }

            @Override
            public String elsewhere() {
                return elsewhere;
            }

            @Override
            public String end(long micros) throws Exception {
                var most = Math.max(0, linear[0].length - (int) Math.round(micros * (double) rate / 1e6)
                        - (elsewhere == null ? 0 : (int) Math.round(late * rate)));
                var after = played + drain(reader, Integer.MAX_VALUE)[0].length;
                return Math.abs(after - most) <= 1 + open ? null : after + " samples to the end, playing through has " + most;
            }

            @Override
            public String wrong(long micros) throws Exception {
                var start = (int) Math.round(micros * (double) rate / 1e6);
                var samples = drain(reader, rate);
                played = samples[0].length;
                elsewhere = null;
                var most = allowed[targets.indexOf(micros)];
                var wrong = wrong(most, samples, start);
                if (open == 0) {
                    return wrong;
                }
                var place = 0;
                for (var off = 1; wrong != null && off <= open; off++) {
                    for (var sign : new int[]{1, -1}) {
                        if (wrong != null && start + sign * off >= 0 && wrong(most, samples, start + sign * off) == null) {
                            wrong = null;
                            place = sign * off;
                        }
                    }
                }
                if (wrong == null) {
                    // a time is rounded to a microsecond, which can take the next sample
                    var here = place;
                    if (exact && found.stream().anyMatch(other -> Math.abs(other - here) > 1)) {
                        return "the sample " + place + " after that of the time, and " + found + " after other seeks";
                    }
                    found.add(place);
                    return null;
                }
                // the fault that has a number: the time is counted from the first sample of the sound
                // by the limit of any target: ffmpeg comes to its state at once at the start of a file, and there alone
                var own = start + (int) Math.round(late * rate);
                var loosest = Arrays.stream(allowed).max().orElse(0);
                for (var off = -open; off <= open; off++) {
                    if (own + off >= 0 && (own + off < linear[0].length ? wrong(loosest, samples, own + off) == null
                            : samples[0].length <= open)) {
                        elsewhere = "the sound of " + Math.round(late * 1e6) + " us later, all the time that it begins from time zero";
                        return null;
                    }
                }
                return wrong;
            }

            private String wrong(double most, float[][] samples, int start) {
                if (samples[0].length < Math.min(rate, linear[0].length - start - 1)) {
                    return "only " + samples[0].length + " samples";
                }
                var length = Math.min(samples[0].length, linear[0].length - start);
                if (length <= 0) {
                    return "samples behind the end";
                }
                if (exact) {
                    for (var channel = 0; channel < channels; channel++) {
                        var at = Arrays.mismatch(samples[channel], 0, length, linear[channel], start,
                                start + length);
                        if (at >= 0) {
                            return "another sample " + at + " after the target";
                        }
                    }
                    return null;
                }
                var error = error(samples, 0, linear, start, length);
                return error <= most ? null : "an RMS error of %.2e, %.2e allowed".formatted(Math.sqrt(error),
                        Math.sqrt(most));
            }

            @Override
            public boolean read() throws Exception {
                return reader.read() != null;
            }

            @Override
            public void close() {
                reader.close();
            }
        });
    }

    // Seeks to targets in each kind of source and states what must hold.
    private static void seeks(CaseRun run, Path file, List<Long> targets, Opener opener) throws Exception {
        var bytes = Files.readAllBytes(file);
        var tally = new Tally();
        for (var origin : Origin.values()) {
            boolean seekable;
            try (var reader = opener.open(origin.open(file, bytes))) {
                seekable = reader.isSeekable();
            }
            run.measure(origin.id() + ".seekable", seekable);
            if (origin == Origin.FILE) {
                tally.expect("file.seekable", seekable, () -> "a file cannot seek");
            }
            if (!seekable) {
                try (var reader = opener.open(origin.open(file, bytes))) {
                    reader.seek(targets.getFirst());
                    tally.expect(origin.id() + ".refused", false, () -> "a seek works though isSeekable() is false");
                } catch (UnsupportedOperationException expected) {
                    tally.expect(origin.id() + ".refused", true, () -> "");
                }
                continue;
            }
            for (var target : targets) {
                try (var reader = opener.open(origin.open(file, bytes))) {
                    if (seek(tally, origin.id() + ".first", reader, target) && target.equals(targets.get(targets.size() / 2))) {
                        end(tally, origin.id() + ".end", reader, target);
                    }
                }
            }
            var chain = new ArrayList<Long>();
            // the first target is the start, which lies behind what is read before the seek
            for (var i = 1; i < targets.size(); i += Math.max(1, targets.size() / 4)) {
                chain.add(targets.get(i));
            }
            for (var target : chain) {
                try (var reader = opener.open(origin.open(file, bytes))) {
                    reader.read();
                    seek(tally, origin.id() + ".forward", reader, target);
                }
            }
            // in one reader: each seek goes on from the last one, also from one that failed
            try (var reader = opener.open(origin.open(file, bytes))) {
                for (var target : chain) {
                    seek(tally, origin.id() + ".chain", reader, target);
                }
            }
            try (var reader = opener.open(origin.open(file, bytes))) {
                // far enough for a stream to have given back its start
                for (var read = true; read; ) {
                    read = reader.read();
                }
                var middle = targets.get(targets.size() / 2);
                if (seek(tally, origin.id() + ".back", reader, middle)) {
                    end(tally, origin.id() + ".back-end", reader, middle);
                }
            }
        }
        tally.state(run);
    }

    // Seeks, and states that the seek works and that what follows is right.
    private static boolean seek(Tally tally, String rule, Reader reader, long target) {
        try {
            reader.seek(target);
            var wrong = reader.wrong(target);
            tally.expect(rule, wrong == null, () -> "seek to " + target + " us: " + wrong);
            if (wrong == null && reader.late()) {
                // the right samples of a time that was not asked for: counted from the first sample and not from time zero
                tally.expect("zero", reader.elsewhere() == null, () -> "seek to " + target + " us: " + reader.elsewhere());
            }
            return wrong == null;
        } catch (Exception failure) {
            tally.expect(rule, false, () -> "seek to " + target + " us: " + failure);
            // Demuxer.seek: Unsupported when the target needs data that can no longer be read
            tally.expect("refusal", failure instanceof MediaException.Unsupported, () -> "seek to " + target
                    + " us: " + failure);
            return false;
        }
    }

    // States that what follows a seek ends where the sound ends that was played through.
    private static void end(Tally tally, String rule, Reader reader, long target) {
        try {
            var wrong = reader.end(target);
            tally.expect(rule, wrong == null, () -> "seek to " + target + " us: " + wrong);
        } catch (Exception failure) {
            tally.expect(rule, false, () -> "seek to " + target + " us, which was right, and played on: " + failure);
        }
    }

    private static float[][] drain(AudioReader reader, int most) throws Exception {
        var out = new float[reader.layout().channels()][0];
        for (var block = reader.read(); block != null; block = reader.read()) {
            var length = out[0].length;
            for (var channel = 0; channel < out.length; channel++) {
                out[channel] = Arrays.copyOf(out[channel], length + block.frames());
                System.arraycopy(block.plane(channel), 0, out[channel], length, block.frames());
            }
            if (out[0].length >= most) {
                break;
            }
        }
        return out;
    }

    /** Returns a file of the first sound alone in the same container, or the file itself where ffmpeg makes none. */
    private static Path alone(Path file) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            if (demuxer.tracks().size() == 1) {
                return file;
            }
        }
        var name = file.getFileName().toString();
        var copy = Scratch.directory("join").resolve("alone-" + ProcessHandle.current().pid() + name.substring(name
                .lastIndexOf('.')));
        var made = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, List.of("-v", "error", "-y",
                "-i", file.toString(), "-map", "0:a:0", "-c", "copy", copy.toString()));
        return made.exitCode() == 0 && Files.size(copy) > 0 ? copy : file;
    }

    private static float[][] decode(CaseRun run, Path file, int channels, List<String> input) throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error"));
        arguments.addAll(input);
        arguments.addAll(List.of("-i", file.toString(), "-map", "0:a:0", "-f", "f32le", "-"));
        var samples = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new)))
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        var out = new float[channels][samples.remaining() / channels];
        for (var i = 0; i < out[0].length; i++) {
            for (var channel : out) {
                channel[i] = samples.get();
            }
        }
        return out;
    }

    private static double error(float[][] left, int leftStart, float[][] right, int rightStart, int length) {
        if (length <= 0) {
            throw new IllegalStateException("nothing to compare");
        }
        var sum = 0.0;
        for (var channel = 0; channel < left.length; channel++) {
            for (var i = 0; i < length; i++) {
                var difference = (double) left[channel][leftStart + i] - right[channel][rightStart + i];
                sum += difference * difference;
            }
        }
        return sum / length / left.length;
    }

    private static List<Case<Media>> videos() {
        var rows = new ArrayList<Case<Media>>();
        var structures = List.of(
                List.of("closed-gop", "keyint=12:min-keyint=12:scenecut=0:bframes=2:open-gop=0"),
                List.of("open-gop", "keyint=12:min-keyint=12:scenecut=0:bframes=3:open-gop=1"),
                List.of("intra-refresh", "keyint=12:intra-refresh=1:scenecut=0:bframes=0"));
        for (var structure : structures) {
            for (var container : List.of(List.of("mp4", "mp4"), List.of("matroska", "mkv"), List.of("mpegts", "ts"),
                    List.of("fragmented-mp4", "mp4"))) {
                var options = new ArrayList<String>();
                if (container.getFirst().equals("mp4")) {
                    options.addAll(List.of("-movflags", "+faststart"));
                } else if (container.getFirst().equals("fragmented-mp4")) {
                    options.addAll(List.of("-movflags", "frag_keyframe+empty_moov+default_base_moof"));
                }
                var h264 = new ArrayList<>(List.of("-c:v", "libx264", "-x264-params", structure.getLast()));
                h264.addAll(options);
                rows.add(video(container.getFirst() + "/h264", structure.getFirst(), container.getLast(), true, h264));
                var hevc = new ArrayList<>(List.of("-c:v", "libx265", "-x265-params", "log-level=error:frame-threads=1:"
                        + structure.getLast()));
                hevc.addAll(options);
                rows.add(video(container.getFirst() + "/hevc", structure.getFirst(), container.getLast(),
                        !structure.getFirst().equals("intra-refresh"), hevc));
            }
        }
        for (var container : List.of(List.of("webm", "webm"), List.of("mp4", "mp4"))) {
            var mp4 = container.getFirst().equals("mp4");
            var vp9 = List.of("-c:v", "libvpx-vp9", "-g", "12", "-auto-alt-ref", "1", "-lag-in-frames", "16");
            var av1 = List.of("-c:v", "libaom-av1", "-cpu-used", "8", "-g", "12", "-lag-in-frames", "19");
            rows.add(video(container.getFirst() + "/vp9", "alternate-references", container.getLast(), true, vp9));
            rows.add(video(container.getFirst() + "/av1", "pyramid", container.getLast(), true, av1));
            if (!mp4) {
                rows.add(video("webm/vp8", "alternate-references", "webm", true, List.of("-c:v", "libvpx", "-g", "12",
                        "-auto-alt-ref", "1", "-lag-in-frames", "16")));
            }
        }
        return rows;
    }

    private static Case<Media> video(String format, String name, String extension, boolean judged,
                                     List<String> options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc2=size=176x144:rate=25:duration=4",
                "-pix_fmt", "yuv420p"));
        arguments.addAll(options);
        return new Case<>(format, name, new Media(Recipe.ffmpeg(extension, arguments.toArray(String[]::new)), judged));
    }

    private static List<Case<Media>> audios() {
        var rows = new ArrayList<Case<Media>>();
        for (var codec : List.of(List.of("aac", "aac", "m4a", "44100"), List.of("mp3", "libmp3lame", "mp3", "44100"),
                List.of("ac3", "ac3", "ac3", "48000"), List.of("eac3", "eac3", "eac3", "48000"),
                List.of("opus", "libopus", "ogg", "48000"),
                List.of("vorbis", "libvorbis", "ogg", "44100"), List.of("flac", "flac", "flac", "44100"),
                List.of("alac", "alac", "m4a", "44100"))) {
            var exact = List.of("mp3", "vorbis", "flac", "alac").contains(codec.getFirst());
            var original = coded(codec.get(2), codec.get(3), "-ac", "2", "-c:a", codec.get(1));
            // the raw frames of AC-3 are no container Smalt opens
            if (!codec.getFirst().endsWith("ac3")) {
                rows.add(new Case<>(codec.get(2) + "/" + codec.getFirst(), "defaults", new Media(original, exact)));
            }
            rows.add(new Case<>("matroska/" + codec.getFirst(), "defaults", new Media(original.then("mka", "-c",
                    "copy"), exact)));
            if (List.of("aac", "mp3", "ac3", "eac3", "opus").contains(codec.getFirst())) {
                rows.add(new Case<>("mpegts/" + codec.getFirst(), "defaults", new Media(original.then("ts", "-c",
                        "copy"), exact)));
            }
        }
        var plain = coded("m4a", "44100", "-ac", "2", "-c:a", "aac", "-aac_pns", "0", "-movflags", "+faststart");
        rows.add(new Case<>("m4a/aac", "no-noise-substitution", new Media(plain, true)));
        rows.add(new Case<>("matroska/aac", "no-noise-substitution", new Media(plain.then("mka", "-c", "copy"), true)));
        rows.add(new Case<>("adts/aac", "no-noise-substitution", new Media(plain.then("aac", "-c", "copy"), true)));
        rows.add(new Case<>("mpegts/aac", "no-noise-substitution", new Media(plain.then("ts", "-c", "copy"), true)));
        rows.add(new Case<>("mp4/opus", "defaults", new Media(coded("mp4", "48000", "-ac", "2", "-c:a", "libopus",
                "-movflags", "+faststart"), false)));
        rows.add(new Case<>("amr/amr", "narrow-band", new Media(coded("amr", "8000", "-ac", "1", "-c:a",
                "libopencore_amrnb", "-b:a", "12.2k"), false)));
        var he = Recipe.hosted("aac-CT_DecoderCheck-sbr_i-ps_i.mp4");
        rows.add(new Case<>("m4a/aac", "he-v2", new Media(he, false)));
        rows.add(new Case<>("matroska/aac", "he-v2", new Media(he.then("mka", "-c", "copy"), false)));
        rows.add(new Case<>("wav/pcm", "defaults", new Media(coded("wav", "44100", "-ac", "2"), true)));
        return rows;
    }

    private static Recipe coded(String extension, String rate, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", SIGNAL.formatted(Integer.parseInt(rate))));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }
}

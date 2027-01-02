package com.github.auties00.smalt.harness.ways;

import java.util.HashMap;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Albums;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Openings;
import com.github.auties00.smalt.testkit.harness.PlainPictures;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.harness.Stills;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.testkit.io.SimulatedStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Every way to open a file gives what the path gives: the same samples, pictures, packets and descriptions. ffmpeg
 * judges the path itself, and a stream without an end plays as the file it begins with.
 */
@Tag("harness")
@Tag("harness-ways")
@DisplayName("Every way to open a file agrees")
public class WaysTest {
    /** The pictures compared: a second of them reaches past the first group of the fragmented files. */
    private static final int FRAMES = 25;

    /**
     * The end of a file, in seconds, which a stream that goes on after it may play otherwise: its padding is trimmed.
     */
    private static final int UNTRIMMED = 2;

    /** What a reader may read past the file before it plays it: more than any buffer or index holds. */
    private static final long TAIL = 64L << 20;

    private static List<Case<Samples.Sample>> audio() {
        return Samples.cases(Openings.audio());
    }

    private static List<Case<Samples.Sample>> video() {
        return Samples.cases(Openings.video());
    }

    @TestFactory
    @DisplayName("audio sounds the same however it is opened")
    Stream<DynamicTest> sounds() throws Exception {
        return Check.of(WaysTest.class).cases("audio", audio(), (sample, run) -> {
            var file = Corpus.file(sample.seconds(Samples.SHORT));
            PlainSound sound = null;
            try (var reader = AudioReader.open(MediaSource.of(file))) {
                sound = PlainSound.of(reader);
                sound.judge(run, file, sample.format());
                var original = Samples.copied(sample);
                if (original.isPresent()) {
                    sound.copied(run, file, sample.format(), Corpus.file(original.get().seconds(Samples.SHORT)), original.get().format());
                }
            } catch (MediaException refused) {
                // stated below
                run.measure("refused", refused.toString());
            }
            agree(run, sample, Contents::audio);
            if (sound != null) {
                sound.requireRead();
            }
        });
    }

    @TestFactory
    @DisplayName("video shows the same pictures however it is opened")
    Stream<DynamicTest> pictures() throws Exception {
        return Check.of(WaysTest.class).cases("video", video(), (sample, run) -> {
            PlainVideo.judge(run, Corpus.file(sample.seconds(Samples.SHORT)));
            agree(run, sample, source -> Contents.video(source, FRAMES));
        });
    }

    @TestFactory
    @DisplayName("the packets and the descriptions are the same however a file is opened")
    Stream<DynamicTest> packets() throws Exception {
        return Check.of(WaysTest.class).cases("packets", Stream.concat(audio().stream(), video().stream()).toList(),
                (sample, run) -> agree(run, sample, Contents::packets));
    }

    @TestFactory
    @DisplayName("probing finds the same however a file is opened")
    Stream<DynamicTest> probe() throws Exception {
        return Check.of(WaysTest.class).cases("probe", Stream.concat(audio().stream(), video().stream()).toList(),
                (sample, run) -> agree(run, sample, source -> Contents.probe(Media.probe(source))));
    }

    @TestFactory
    @DisplayName("a picture is the same however it is opened")
    Stream<DynamicTest> stills() throws Exception {
        return Check.of(WaysTest.class).cases("image", Stream.concat(Stills.cases().stream(), Albums.cases().stream())
                .toList(), (image, run) -> {
            var file = Corpus.file(image.width(Stills.SMALL));
            pictures(run, file, image, others());
            PlainPictures.judge(run, file, image, Contents.shown(file, image.options()));
        });
    }

    /**
     * States that a picture file gives all it holds, and the same through some ways as through its path.
     *
     * @param run the run
     * @param file the file
     * @param image its row, whose options say what it holds
     * @param others the ways
     */
    public static void pictures(CaseRun run, Path file, Stills.Image image, List<Ways.Way> others) throws Exception {
        try (var ways = new Ways(file)) {
            var plain = Contents.picture(() -> ways.open(Ways.Way.FILE));
            for (var part : plain.entrySet()) {
                // a format without frames, pages or metadata, as an icon is, has none in any way
                var needed = switch (part.getKey()) {
                    case "frames", "pages" -> image.options().startsWith("six-" + part.getKey());
                    case "metadata" -> !image.format().equals("ico");
                    default -> true;
                };
                run.expect("file." + part.getKey(), !needed || !part.getValue().toString().startsWith("refused"),
                        "the file itself: " + part.getValue());
            }
            for (var way : others) {
                compare(run, file, way, false, plain, () -> Contents.picture(() -> ways.open(way)));
            }
        }
    }

    @TestFactory
    @DisplayName("a stream that never ends plays as the file it begins with")
    Stream<DynamicTest> endless() throws Exception {
        return Check.of(WaysTest.class).cases("endless", Openings.endless(), WaysTest::endless);
    }

    private static List<Ways.Way> others() {
        return Arrays.stream(Ways.Way.values()).filter(way -> way != Ways.Way.FILE).toList();
    }

    private static void agree(CaseRun run, Samples.Sample sample,
                              Throwing.Function<MediaSource, Map<String, Object>> read) throws Exception {
        agree(run, Corpus.file(sample.seconds(Samples.SHORT)), Openings.measured(sample), others(), read);
    }

    /**
     * States that a file gives the same through some ways as through its path.
     *
     * @param run the run
     * @param file the file
     * @param measured whether the file does not say how long it is ({@link Openings#measured})
     * @param others the ways
     * @param read lists what a source gives, as {@link Contents} does
     */
    public static void agree(CaseRun run, Path file, boolean measured, List<Ways.Way> others,
                             Throwing.Function<MediaSource, Map<String, Object>> read) throws Exception {
        try (var ways = new Ways(file)) {
            Map<String, Object> plain;
            try (var source = ways.open(Ways.Way.FILE)) {
                plain = read.apply(source);
            } catch (MediaException refused) {
                // these are files other tools read, so nothing is left to compare
                run.expect("file.opens", false, "the file itself is refused: " + refused);
                return;
            }
            run.measure("plain", plain.entrySet().stream().filter(part -> !part.getKey().equals(Contents.END)).map(part -> part.getKey() + "=" + brief(part.getValue()))
                    .toList());
            for (var way : others) {
                compare(run, file, way, measured, plain, () -> {
                    try (var source = ways.open(way)) {
                        return read.apply(source);
                    }
                });
            }
        }
    }

    private static void compare(CaseRun run, Path file, Ways.Way way, boolean measured, Map<String, Object> plain,
                                Throwing.Supplier<Map<String, Object>> read) throws Exception {
        Map<String, Object> parts;
        try {
            parts = read.get();
        } catch (MediaException | IOException refused) {
            run.expect(way.id() + ".opens", false, "the path opens, this way gives " + refused);
            return;
        }
        for (var part : plain.entrySet()) {
            if (part.getKey().equals(Contents.END)) {
                continue;
            }
            var value = parts.get(part.getKey());
            var same = part.getValue().equals(value);
            if (part.getKey().equals("duration") && way.once() && measured) {
                same |= value.equals(-1L);
            } else if (part.getKey().equals("duration") && way.once() && Long.valueOf(-1).equals(value) && parts.containsKey(Contents.END) && fragmented(file)) {
                // how long the fragments are shows only when they came; then it has to be said, and exactly
                var end = parts.get(Contents.END);
                run.expect(way.id() + ".duration", part.getValue().equals(end), difference(part.getValue(), end) + ", when all is read");
                continue;
            }
            run.expect(way.id() + "." + part.getKey(), same, difference(part.getValue(), value)
                    + (same || !part.getKey().equals("duration") ? "" : one(file, (Long) part.getValue(), value)));
        }
    }

    /**
     * Says that the duration of a file with several tracks is that of one of them, without the time before it (H184), where
     * the other way gives the time at which the last of them ends.
     */
    private static String one(Path file, long micros, Object value) throws Exception {
        if (!(value instanceof Long other)) {
            return "";
        }
        // either way may be the one that is wrong
        return one(file, micros, other.longValue()).isEmpty() ? one(file, other.longValue(), micros) : one(file, micros, other.longValue());
    }

    /** {@return whether a movie has fragments, whose boxes stand at the level of the file} */
    private static boolean fragmented(Path file) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(file)) {
            var head = java.nio.ByteBuffer.allocate(16);
            for (var at = 0L; at + 8 <= channel.size(); ) {
                head.clear();
                channel.read(head, at);
                var size = Integer.toUnsignedLong(head.getInt(0));
                var type = head.getInt(4);
                if (at == 0 && type != 0x66747970 && type != 0x73747970) {
                    return false;
                }
                if (type == 0x6D6F6F66 || type == 0x216D6F66) {
                    return true;
                }
                size = size == 1 ? head.getLong(8) : size;
                if (size < 8) {
                    return false;
                }
                at += size;
            }
            return false;
        }
    }

    private static String one(Path file, long micros, long other) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var spans = new HashMap<Integer, long[]>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.pts() != Packet.NO_TIMESTAMP) {
                    var span = spans.computeIfAbsent(packet.trackId(), _ -> new long[]{Long.MAX_VALUE, Long.MIN_VALUE});
                    span[0] = Math.min(span[0], packet.pts());
                    span[1] = Math.max(span[1], packet.pts() + Math.max(0, packet.duration()));
                }
            }
            var end = demuxer.tracks().stream().filter(track -> spans.containsKey(track.id())).mapToLong(track -> track.timeBase()
                    .toMicros(spans.get(track.id())[1])).max().orElse(-1);
            // the file may leave out some of the last packet, and of the first
            return Math.abs(end - other) <= 10_000 && demuxer.tracks().stream().filter(track -> spans.size() > 1 && spans.containsKey(track.id())).anyMatch(
                    track -> Math.abs(track.timeBase().toMicros(spans.get(track.id())[1] - spans.get(track.id())[0]) - micros)
                    <= 1_000) ? ", the length of one of its tracks, and not where the last one ends" : "";
        }
    }

    private static String difference(Object expected, Object actual) {
        if (expected instanceof List<?> all && actual instanceof List<?> some) {
            for (var index = 0; index < Math.min(all.size(), some.size()); index++) {
                if (!all.get(index).equals(some.get(index))) {
                    return "entry " + index + " of " + all.size() + " is " + brief(some.get(index)) + ", not "
                            + brief(all.get(index));
                }
            }
            return some.size() + " entries, not " + all.size();
        }
        return brief(actual) + ", not " + brief(expected);
    }

    private static String brief(Object value) {
        if (value instanceof List<?> list && list.size() > 8) {
            return list.size() + " entries of checksum " + Integer.toHexString(list.toString().hashCode());
        }
        var text = String.valueOf(value);
        return text.length() > 600 ? text.substring(0, 600) + "..." : text;
    }

    private static void endless(Openings.Endless endless, CaseRun run) throws Exception {
        try (var ways = new Ways(Corpus.file(endless.sample().seconds(Samples.SHORT)))) {
            var plain = new Contents.Sound();
            long limit;
            int rate;
            try (var reader = AudioReader.open(ways.open(Ways.Way.FILE))) {
                plain.read(reader, Long.MAX_VALUE);
                rate = reader.sampleRate();
                limit = plain.frames - (long) UNTRIMMED * rate;
            }
            run.measure("compared", limit);
            // the file has to be long enough for the comparison to mean something
            run.expect("input", limit > 30L * rate, plain.frames + " samples in the file");
            plain = new Contents.Sound();
            try (var reader = AudioReader.open(ways.open(Ways.Way.FILE))) {
                plain.read(reader, limit);
            }
            var tail = endless.tail().apply(ways.data());
            var uri = ways.endless(tail, TAIL);
            // ffmpeg plays the same address, so the stream is a fair one
            var lines = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", uri.toString(), "-t",
                    Long.toString(limit / rate), "-c:a", "pcm_s16le", "-f", "framecrc", "-"), StandardCharsets.UTF_8)
                    .lines().filter(line -> !line.startsWith("#")).map(line -> line.split(",")).toList();
            var played = lines.stream().mapToLong(fields -> Long.parseLong(fields[3].strip())).sum();
            run.expect("ffmpeg", played >= limit - rate, "ffmpeg plays " + played + " samples of the stream");
            var before = ways.exhausted();
            play(run, "http", plain, limit, () -> MediaSource.of(uri));
            run.expect("http.leaves", ways.exhausted() == before, "the client read " + (TAIL >> 20)
                    + " MB past the file without playing it");
            var stream = new Tail(tail, TAIL);
            play(run, "stream", plain, limit, () -> MediaSource.of(new SequenceInputStream(SimulatedStream.of(
                    ways.data()), stream), -1));
            run.expect("stream.leaves", stream.left > 0, "the reader took " + (TAIL >> 20)
                    + " MB past the file without playing it");
        }
    }

    private static void play(CaseRun run, String way, Contents.Sound plain, long limit,
                             Contents.Opener opener) throws Exception {
        var sound = new Contents.Sound();
        try (var source = opener.open(); var reader = AudioReader.open(source)) {
            sound.read(reader, limit);
        } catch (MediaException | IOException refused) {
            run.expect(way + ".plays", false, "after " + sound + ": " + refused);
            return;
        }
        run.expect(way + ".samples", sound.toString().equals(plain.toString()), sound + ", not " + plain);
    }

    /** What follows a file, over and over up to a limit that a reader never needs. */
    private static final class Tail extends InputStream {
        private final byte[] data;
        long left;
        private ByteArrayInputStream current = new ByteArrayInputStream(new byte[0]);

        Tail(byte[] data, long limit) {
            this.data = data;
            this.left = limit;
        }

        @Override
        public int read() {
            var one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (length == 0) {
                return 0;
            }
            if (left <= 0) {
                return -1;
            }
            if (current.available() == 0) {
                current = new ByteArrayInputStream(data);
            }
            var count = current.read(buffer, offset, length);
            left -= count;
            return count;
        }
    }
}

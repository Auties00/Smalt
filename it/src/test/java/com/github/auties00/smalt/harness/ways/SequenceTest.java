package com.github.auties00.smalt.harness.ways;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.preview.Thumbnails;
import com.github.auties00.smalt.testkit.Dumps;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Albums;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Openings;
import com.github.auties00.smalt.testkit.harness.Programs;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.harness.Stills;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.testkit.image.PictureDump;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Random sequences of operations on one source and one reader: each gives what a fresh reader over the path gives that
 * did nothing but the last seek. What came before must not show, neither in the reader nor in the source.
 */
@Tag("harness")
@Tag("harness-ways")
@DisplayName("Random sequences of operations equal a fresh reader")
public class SequenceTest {
    /** Programs of a case, and the operations of each: two in three seeks and reads, so several of each. */
    private static final int PROGRAMS = 4;
    private static final int OPERATIONS = 10;

    /** The ways a program draws from: those whose sources hold something between two reads. */
    private static final List<Ways.Way> WAYS = List.of(Ways.Way.FILE, Ways.Way.CHANNEL, Ways.Way.HTTP_RANGES,
            Ways.Way.HTTP_SHORT_PARTS, Ways.Way.SHORT_READS);

    private static final String REFUSED = "refused";

    /** One step: what to do, and two numbers from 0 to 1 that say where and how much. */
    private record Operation(String name, double place, int amount) {
        @Override
        public String toString() {
            return "%s(%.4f, %d)".formatted(name, place, amount);
        }
    }

    /** What the operations run on; reading gives a text that holds everything that was read. */
    private interface Subject extends AutoCloseable {
        void seek(long micros) throws Exception;

        String read(int amount) throws Exception;

        @Override
        default void close() throws Exception {
        }
    }

    private static Operation draw(Random random, List<String> names) {
        // a seek in ten goes past the end, and one to the start
        var place = switch (random.nextInt(10)) {
            case 0 -> 1.1;
            case 1 -> 0;
            default -> random.nextDouble();
        };
        return new Operation(names.get(random.nextInt(names.size())), place, 1 + random.nextInt(8));
    }

    @TestFactory
    @DisplayName("audio: reads, seeks, probes and tags")
    Stream<DynamicTest> audio() throws Exception {
        return Check.of(SequenceTest.class).cases("audio-sequence", Samples.cases(Openings.audio()), (sample, run) -> {
            var file = Corpus.file(sample.seconds(Samples.SHORT));
            timed(run, new Timed(file, SequenceTest::sound), false);
        });
    }

    private static Subject sound(MediaSource source) throws Exception {
        var reader = AudioReader.open(source);
        return new Subject() {
            @Override
            public void seek(long micros) throws Exception {
                reader.seek(micros);
            }

            @Override
            public String read(int amount) throws Exception {
                var sound = new Contents.Sound();
                sound.read(reader, amount * 3000L);
                return sound.toString();
            }

            @Override
            public void close() {
                reader.close();
            }
        };
    }

    @TestFactory
    @DisplayName("video: reads, seeks, thumbnails, probes and tags")
    Stream<DynamicTest> video() throws Exception {
        return Check.of(SequenceTest.class).cases("video-sequence", movies(), (sample, run) -> {
            var file = Corpus.file(sample.seconds(Samples.SHORT));
            timed(run, new Timed(file, SequenceTest::pictures), true);
        });
    }

    private static Subject pictures(MediaSource source) throws Exception {
        var reader = VideoReader.open(source);
        return new Subject() {
            @Override
            public void seek(long micros) throws Exception {
                reader.seek(micros);
            }

            @Override
            public String read(int amount) throws Exception {
                var text = new StringBuilder();
                for (var index = 0; index < amount; index++) {
                    var frame = reader.read();
                    text.append(frame == null ? "end" : frame.pts() + " " + PictureDump.picture(frame.picture()))
                            .append('\n');
                }
                return text.toString();
            }

            @Override
            public void close() {
                reader.close();
            }
        };
    }

    /** What a program reads of a file with time in it. */
    public enum Part {
        /** The samples of its sound. */
        SOUND,
        /** Its pictures. */
        PICTURES,
        /** Its packets. */
        PACKETS
    }

    /**
     * States the rule of this class for one program on one file.
     *
     * @param run the run
     * @param file the file
     * @param part what the program reads
     * @param micros the length of the file, in microseconds
     * @param seed the seed of the program
     * @param operations the operations of the program
     */
    public static void program(CaseRun run, Path file, Part part, long micros, long seed, int operations)
            throws Exception {
        var timed = new Timed(file, switch (part) {
            case SOUND -> SequenceTest::sound;
            case PICTURES -> SequenceTest::pictures;
            case PACKETS -> source -> packets(Containers.openDemuxer(source));
        });
        try (var ways = new Ways(file)) {
            Programs.check(run, "fresh", seed, 1, operations, random -> draw(random, operations(part == Part.PICTURES)),
                    program -> execute(ways, timed, micros, program));
        }
    }

    /**
     * States the rule of this class for one program on one picture file.
     *
     * @param run the run
     * @param file the file
     * @param format its format, as the rows of {@link Stills} name it
     * @param seed the seed of the program
     * @param operations the operations of the program
     */
    public static void program(CaseRun run, Path file, String format, long seed, int operations) throws Exception {
        try (var ways = new Ways(file)) {
            Programs.check(run, "fresh", seed, 1, operations, random -> draw(random, operations(format)),
                    program -> execute(ways, file, program));
        }
    }

    private static List<String> operations(boolean pictures) {
        return List.of("read", "read", "read", "seek", "seek", "seek", "seek", "probe", "tags", pictures ? "thumbnail"
                : "read");
    }

    private static List<String> operations(String format) {
        return List.of("decode", "small", "region", "probe", format.equals("ico") ? "small" : "metadata", "frame",
                "frame", "frame", "frame-seek", "page", "page");
    }

    @TestFactory
    @DisplayName("packets: reads and seeks of every container")
    Stream<DynamicTest> packets() throws Exception {
        return Check.of(SequenceTest.class).cases("packet-sequence", Stream.concat(
                Samples.cases(Openings.audio()).stream(), movies().stream()).toList(),
                (sample, run) -> {
                    var file = Corpus.file(sample.seconds(Samples.SHORT));
                    timed(run, new Timed(file, source -> packets(Containers.openDemuxer(source))), false);
                });
    }

    private static Subject packets(Demuxer demuxer) {
        return new Subject() {
            @Override
            public void seek(long micros) throws Exception {
                demuxer.seek(micros);
            }

            @Override
            public String read(int amount) throws Exception {
                var text = new StringBuilder();
                for (var index = 0; index < amount; index++) {
                    var packet = demuxer.read();
                    text.append(packet == null ? "end" : packet.trackId() + " " + packet.pts() + " " + packet.flags()
                            + " " + Dumps.crc32(packet.data())).append('\n');
                }
                return text.toString();
            }

            @Override
            public void close() {
                demuxer.close();
            }
        };
    }

    private static List<Case<Samples.Sample>> movies() {
        return Samples.cases(Openings.video());
    }

    /** A file with time in it, and what opens a reader of it. */
    private record Timed(Path file, Throwing.Function<MediaSource, Subject> open) {
        Subject fresh() throws Exception {
            return open.apply(MediaSource.of(file));
        }
    }

    private static void timed(CaseRun run, Timed timed, boolean pictures) throws Exception {
        long duration;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(timed.file()))) {
            duration = demuxer.durationMicros();
            // the files are this long; not every container says so
            duration = duration > 0 ? duration : Samples.SHORT * 1_000_000L;
        } catch (MediaException refused) {
            run.expect("file.opens", false, "the file itself is refused: " + refused);
            return;
        }
        var length = duration;
        try (var ways = new Ways(timed.file())) {
            Programs.check(run, "fresh", PROGRAMS, OPERATIONS, random -> draw(random, operations(pictures)),
                    program -> execute(ways, timed, length, program));
        }
    }

    private static String execute(Ways ways, Timed timed, long duration, List<Operation> program) throws Exception {
        // the program chooses its source, so that it is the same when it runs again
        var way = WAYS.get(program.getFirst().amount() % WAYS.size());
        try (var source = ways.open(way)) {
            var subject = timed.open().apply(source);
            var fresh = new Subject[]{timed.fresh()};
            try {
                for (var index = 0; index < program.size(); index++) {
                    var operation = program.get(index);
                    var micros = Math.round(operation.place() * duration);
                    String expected;
                    String actual;
                    switch (operation.name()) {
                        case "read" -> {
                            expected = attempt(() -> fresh[0].read(operation.amount()));
                            actual = attempt(() -> subject.read(operation.amount()));
                        }
                        case "seek" -> {
                            fresh[0].close();
                            fresh[0] = timed.fresh();
                            expected = attempt(() -> {
                                fresh[0].seek(micros);
                                return "";
                            });
                            actual = attempt(() -> {
                                subject.seek(micros);
                                return "";
                            });
                        }
                        case "probe" -> {
                            expected = attempt(() -> Contents.probe(Media.probe(timed.file())).toString());
                            actual = attempt(() -> Contents.probe(Media.probe(source)).toString());
                        }
                        case "tags" -> {
                            expected = attempt(() -> TagEditor.read(timed.file()).toString());
                            actual = attempt(() -> TagEditor.read(source).toString());
                        }
                        default -> {
                            expected = attempt(() -> PictureDump.picture(Thumbnails.at(timed.file(), micros)
                                    .picture()));
                            actual = attempt(() -> PictureDump.picture(Thumbnails.at(source, micros).picture()));
                        }
                    }
                    if (expected.startsWith(REFUSED)) {
                        // each of these can be done to each of these files
                        return "step " + index + " " + operation + " is " + expected + " by a fresh reader of the file";
                    }
                    if (!expected.equals(actual)) {
                        return "over " + way.id() + ", step " + index + " " + operation + " gives " + brief(actual)
                                + ", a fresh reader " + brief(expected);
                    }
                }
                return null;
            } finally {
                subject.close();
                fresh[0].close();
            }
        }
    }

    /** Returns what an operation gives, or how it fails: a refusal is as much part of the answer as samples are. */
    private static String attempt(Throwing.Supplier<String> operation) throws Exception {
        try {
            return operation.get();
        } catch (MediaException | IOException | UnsupportedOperationException refused) {
            return REFUSED + " with " + refused;
        }
    }

    private static String brief(String text) {
        return text.length() > 300 ? text.substring(0, 300) + "..." : text;
    }

    @TestFactory
    @DisplayName("pictures: whole, small, in part, their frames, pages and metadata, in any order")
    Stream<DynamicTest> pictures() throws Exception {
        return Check.of(SequenceTest.class).cases("image-sequence", Stream.concat(Stills.cases().stream(), Albums
                .cases().stream()).toList(), (image, run) -> {
            var file = Corpus.file(image.width(Stills.SMALL));
            try (var ways = new Ways(file)) {
                Programs.check(run, "fresh", PROGRAMS, OPERATIONS, random -> draw(random, operations(image.format())),
                        program -> execute(ways, file, program));
            }
        });
    }

    private static String execute(Ways ways, Path file, List<Operation> program) throws Exception {
        var way = WAYS.get(program.getFirst().amount() % WAYS.size());
        try (var source = ways.open(way); var album = new Album(source)) {
            // what the animation reader of the program has done since its last seek
            var micros = -1L;
            var frames = 0;
            for (var index = 0; index < program.size(); index++) {
                var operation = program.get(index);
                String expected;
                try (var fresh = new Album(MediaSource.of(file))) {
                    if (operation.name().equals("frame-seek")) {
                        micros = Math.round(operation.place() * 1_200_000);
                        frames = 0;
                    }
                    if (operation.name().startsWith("frame")) {
                        if (micros >= 0) {
                            fresh.apply("frame-seek", micros, 0);
                        }
                        for (var frame = 0; frame < frames; frame++) {
                            fresh.apply("frame", 0, 0);
                        }
                    }
                    if (operation.name().equals("frame")) {
                        frames++;
                    }
                    expected = operation.name().equals("frame-seek") ? "" : fresh.apply(operation.name(), 0,
                            operation.amount());
                }
                if (expected.startsWith(REFUSED) && !operation.name().startsWith("frame")
                        && !operation.name().equals("page")) {
                    return "step " + index + " " + operation + " is " + expected + " by a fresh reader of the file";
                }
                var actual = album.apply(operation.name(), Math.max(0, micros), operation.amount());
                if (!operation.name().equals("frame-seek") && !expected.equals(actual)) {
                    return "over " + way.id() + ", step " + index + " " + operation + " gives " + brief(actual)
                            + ", a fresh reader " + brief(expected);
                }
            }
            return null;
        }
    }

    /** One source of a picture file with the readers that were opened on it. */
    private static final class Album implements AutoCloseable {
        private final MediaSource source;
        private AnimationReader animation;
        private PageReader pages;

        Album(MediaSource source) {
            this.source = source;
        }

        String apply(String operation, long micros, int amount) throws Exception {
            return attempt(() -> switch (operation) {
                case "decode" -> Contents.image(Images.decode(source));
                case "small" -> Contents.image(Images.decode(source, ImageDecoderOptions.ofMinimumSize(10 * amount,
                        10 * amount)));
                case "region" -> Contents.image(Images.decode(source, ImageDecoderOptions.builder().region(
                        new Region(amount, 2 * amount, 5 + amount, 1 + amount)).build()));
                case "probe" -> Images.probe(source).toString();
                case "metadata" -> Contents.metadata(ImageMetadata.read(source));
                case "frame" -> Contents.frames(animation(), 1).toString();
                case "frame-seek" -> {
                    animation().seek(micros);
                    yield "";
                }
                default -> {
                    if (pages == null) {
                        pages = Images.openPages(source);
                    }
                    var page = amount % pages.pageCount();
                    yield pages.probe(page) + " " + Contents.image(pages.read(page));
                }
            });
        }

        private AnimationReader animation() throws Exception {
            if (animation == null) {
                animation = Images.openAnimation(source);
            }
            return animation;
        }

        @Override
        public void close() {
            if (animation != null) {
                animation.close();
            }
            if (pages != null) {
                pages.close();
            }
            source.close();
        }
    }
}

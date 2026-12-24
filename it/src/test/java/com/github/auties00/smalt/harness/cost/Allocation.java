package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.preview.Thumbnails;
import com.github.auties00.smalt.testkit.ChildJvm;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.container.CountingSource;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Meter;
import com.github.auties00.smalt.testkit.harness.PacketTable;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.video.VideoReader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What seeks and thumbnails allocate, measured in a JVM of its own where the figure depends on the code and the file
 * alone: one thread, no escape analysis, which would remove allocations once a method is compiled, and the scalar
 * kernels, since vector kernels allocate until they are compiled.
 */
final class Allocation {
    private static final List<String> OPTIONS = List.of("-Xmx768m", "-XX:-DoEscapeAnalysis", "-Dsmalt.simd=false",
            "-Dsmalt.threads=1");

    /** The tables and the state of a decoder: probability, quantizer and transform tables take some megabytes. */
    private static final long TABLES = 4L << 20;

    private Allocation() {
        throw new AssertionError();
    }

    /**
     * Runs an operation on the short and the long file and states its rules.
     *
     * @param sample the files
     * @param run the run
     * @param operation the operation, a case of {@link #measure}
     * @param names the names of the steps it measures
     */
    static void judge(Samples.Sample sample, CaseRun run, String operation, List<String> names) throws Exception {
        var brief = Corpus.file(sample.seconds(Samples.SHORT));
        var extended = Corpus.file(sample.seconds(Samples.LONG));
        var counts = Arrays.stream(ChildJvm.output(OPTIONS, Allocation.class, operation, brief.toString(),
                extended.toString()).split(" ")).mapToLong(Long::parseLong).toArray();
        var briefTable = PacketTable.of(run, brief);
        var table = PacketTable.of(run, extended);
        var limit = limit(sample, run, extended, table);
        for (var i = 0; i < names.size(); i++) {
            var allocated = counts[names.size() + i];
            run.measure(names.get(i) + ".short.allocated", counts[i]);
            run.atMost(names.get(i) + ".growth.allocated", allocated - counts[i], Budgets.growth(briefTable, table, 1),
                    Budgets.GROWTH_REASON);
            run.atMost(names.get(i) + ".allocated", allocated, limit, "what is decoded, twice the bytes that may be"
                    + " read, the index, and the tables of the decoder");
        }
    }

    /**
     * Returns the most a seek or a thumbnail may allocate whatever the length of the file: the pictures or samples that
     * may be decoded for it, the bytes that may be read for it, once as buffers and once as packets, the index, and the
     * tables and the state of a decoder.
     */
    private static long limit(Samples.Sample sample, CaseRun run, Path file, PacketTable table) throws Exception {
        var stream = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_streams",
                file.toString()), "streams", 0);
        long decoded;
        double seconds;
        if (Json.at(stream, "codec_type").equals("video")) {
            // a full picture buffer of 16 and the current picture in 4:2:0 at 16 bits, and one as RGBA before and after
            // it is turned and scaled
            var pixels = number(stream, "width") * number(stream, "height");
            decoded = 17 * pixels * 3 + 2 * pixels * 4;
            seconds = 2 * table.longestKeyInterval(0);
        } else {
            decoded = (long) (Budgets.SEEK_SECONDS * number(stream, "sample_rate") * number(stream, "channels")
                    * Float.BYTES);
            seconds = Budgets.SEEK_SECONDS;
        }
        return decoded + 2 * Budgets.seekBytes(Budgets.container(sample.format()), table, seconds)
                + Budgets.indexAllocation(table) + TABLES;
    }

    private static long number(Object stream, String key) {
        return Long.parseLong(Json.at(stream, key).toString());
    }

    /** Prints the bytes each step allocates on the short file, then on the long one. */
    public static void main(String[] arguments) throws Exception {
        // loads the classes and builds their tables
        measure(arguments[0], arguments[1], Samples.SHORT);
        var counts = new ArrayList<>(measure(arguments[0], arguments[1], Samples.SHORT));
        counts.addAll(measure(arguments[0], arguments[2], Samples.LONG));
        System.out.println(String.join(" ", counts));
    }

    private static List<String> measure(String operation, String file, int seconds) throws Exception {
        var source = new CountingSource(Files.readAllBytes(Path.of(file)));
        return switch (operation) {
            case "audio-seek" -> {
                try (var reader = AudioReader.open(source)) {
                    assertNotNull(reader.read());
                    yield List.of(count(() -> {
                        reader.seek(seconds * 900_000L);
                        assertNotNull(reader.read());
                    }), count(() -> {
                        reader.seek(seconds * 700_000L);
                        assertNotNull(reader.read());
                    }));
                }
            }
            case "video-seek" -> {
                try (var reader = VideoReader.open(source)) {
                    yield List.of(count(() -> {
                        reader.seek(Math.round((seconds - VideoSeekCostTest.FIRST) * 1e6));
                        assertNotNull(reader.read());
                    }), count(() -> {
                        reader.seek(Math.round((seconds - VideoSeekCostTest.SECOND) * 1e6));
                        assertNotNull(reader.read());
                    }));
                }
            }
            case "thumbnail" -> List.of(count(() -> assertNotNull(Thumbnails.at(source,
                    Math.round((seconds - VideoSeekCostTest.FIRST) * 1e6)))));
            default -> throw new IllegalArgumentException(operation);
        };
    }

    private static String count(Throwing.Runnable operation) throws Exception {
        var before = Meter.allocatedBytes();
        operation.run();
        return Long.toString(Meter.allocatedBytes() - before);
    }
}

package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.preview.Thumbnails;
import com.github.auties00.smalt.testkit.container.CountingSource;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Meter;
import com.github.auties00.smalt.testkit.harness.PacketTable;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What a video seek and a thumbnail read and decode: the group of pictures of the target, wherever it is.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: video seeks and thumbnails")
class VideoSeekCostTest {
    /** The pictures a decoder may hold back before the target: the largest picture buffer of H.264 and HEVC. */
    private static final int REORDERED = 16;

    private static final String REASON = "the group of pictures of the target and the one before it, plus the index";

    @TestFactory
    @DisplayName("a seek costs the group of pictures of its target, in a short and in a long file")
    Stream<DynamicTest> seeks() throws Exception {
        return Check.of(VideoSeekCostTest.class).cases("video-seek", Samples.cases(Samples.video()),
                VideoSeekCostTest::seek);
    }

    @TestFactory
    @DisplayName("a thumbnail costs the group of pictures of its time, in a short and in a long file")
    Stream<DynamicTest> thumbnails() throws Exception {
        return Check.of(VideoSeekCostTest.class).cases("thumbnail", Samples.cases(Samples.video()),
                VideoSeekCostTest::thumbnail);
    }

    /**
     * The times looked at, before the end of the file: 4.8 s into one of the repeated clips of 10 s, where the short
     * and the long file hold the same pictures, late in the longest group of pictures of each encoder (at least 128
     * pictures).
     */
    static final double FIRST = 5.2;

    /** The time of the second seek of a reader, back from the first, likewise. */
    static final double SECOND = 25.2;

    private static void seek(Samples.Sample sample, CaseRun run) throws Exception {
        for (var seconds : new int[]{Samples.SHORT, Samples.LONG}) {
            var path = Corpus.file(sample.seconds(seconds));
            var table = PacketTable.of(run, path);
            var file = Files.readAllBytes(path);
            var name = seconds == Samples.SHORT ? "short." : "long.";
            try (var meter = Meter.of(List.of(decoder(file)))) {
                var source = new CountingSource(file);
                try (var reader = VideoReader.open(source)) {
                    for (var before : new double[]{FIRST, SECOND}) {
                        source.reset();
                        var cost = meter.measure(() -> {
                            reader.seek(Math.round((seconds - before) * 1e6));
                            assertNotNull(reader.read());
                        });
                        judge(sample, run, name + (before == FIRST ? "first" : "repeat"), table, seconds - before,
                                source.bytes, cost.packets());
                    }
                }
            }
        }
        Allocation.judge(sample, run, "video-seek", List.of("first", "repeat"));
    }

    private static void thumbnail(Samples.Sample sample, CaseRun run) throws Exception {
        for (var seconds : new int[]{Samples.SHORT, Samples.LONG}) {
            var path = Corpus.file(sample.seconds(seconds));
            var table = PacketTable.of(run, path);
            var file = Files.readAllBytes(path);
            try (var meter = Meter.of(List.of(decoder(file)))) {
                var source = new CountingSource(file);
                var cost = meter.measure(() -> assertNotNull(Thumbnails.at(source,
                        Math.round((seconds - FIRST) * 1e6))));
                judge(sample, run, seconds == Samples.SHORT ? "short" : "long", table, seconds - FIRST, source.bytes,
                        cost.packets());
            }
        }
        Allocation.judge(sample, run, "thumbnail", List.of("thumbnail"));
    }

    private static void judge(Samples.Sample sample, CaseRun run, String name, PacketTable table, double seconds,
                              long bytes, long packets) {
        // the video is the first stream of every file; a transport stream has no index and is searched
        var stretch = 2 * table.longestKeyInterval(0);
        run.expect("counter", packets > 0, "no packet was counted, although a picture came out");
        run.atMost(name + ".bytes", bytes, Budgets.seekBytes(Budgets.container(sample.format()), table, stretch),
                REASON);
        run.atMost(name + ".packets", packets, table.packetsTo(0, seconds) + REORDERED,
                "the pictures from the key frame to the target, and those held back for reordering");
    }

    private static Class<?> decoder(byte[] file) throws Exception {
        try (var reader = VideoReader.open(new CountingSource(file));
             var decoder = VideoDecoders.create(reader.track(), VideoDecoderOptions.defaults())) {
            return decoder.getClass();
        }
    }
}

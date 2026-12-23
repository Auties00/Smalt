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
    /** The pictures a decoder may hold back before the target comes out: the largest picture buffer of H.264 and HEVC. */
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

    private static void seek(Samples.Sample sample, CaseRun run) throws Exception {
        for (var seconds : new int[]{Samples.SHORT, Samples.LONG}) {
            var path = Corpus.file(sample.seconds(seconds));
            var table = PacketTable.of(run, path);
            var file = Files.readAllBytes(path);
            var name = seconds == Samples.SHORT ? "short." : "long.";
            try (var meter = Meter.of(List.of(decoder(file)))) {
                var source = new CountingSource(file);
                try (var reader = VideoReader.open(source)) {
                    source.reset();
                    var first = meter.measure(() -> {
                        reader.seek(Math.round(table.seconds() * 0.93e6));
                        assertNotNull(reader.read());
                    });
                    judge(sample, run, name + "first", table, source.bytes, first);
                    source.reset();
                    var repeat = meter.measure(() -> {
                        reader.seek(Math.round(table.seconds() * 0.71e6));
                        assertNotNull(reader.read());
                    });
                    judge(sample, run, name + "repeat", table, source.bytes, repeat);
                }
            }
        }
    }

    private static void thumbnail(Samples.Sample sample, CaseRun run) throws Exception {
        for (var seconds : new int[]{Samples.SHORT, Samples.LONG}) {
            var path = Corpus.file(sample.seconds(seconds));
            var table = PacketTable.of(run, path);
            var file = Files.readAllBytes(path);
            try (var meter = Meter.of(List.of(decoder(file)))) {
                var source = new CountingSource(file);
                var cost = meter.measure(() -> assertNotNull(Thumbnails.at(source,
                        Math.round(table.seconds() * 0.93e6))));
                judge(sample, run, seconds == Samples.SHORT ? "short" : "long", table, source.bytes, cost);
            }
        }
    }

    private static void judge(Samples.Sample sample, CaseRun run, String name, PacketTable table, long bytes,
                              Meter.Cost cost) {
        // the video is the first stream of every file; a transport stream without an index is searched for the key frame
        var stretch = 2 * table.longestKeyInterval(0);
        run.measure(name + ".allocated", cost.allocated());
        run.expect("counter", cost.packets() > 0, "no packet was counted, although a picture came out");
        run.atMost(name + ".bytes", bytes, Budgets.seekBytes(Budgets.container(sample.format()),
                table, stretch), REASON);
        run.atMost(name + ".packets", cost.packets(), table.mostPackets(0, table.longestKeyInterval(0)) + REORDERED,
                "the pictures from the key frame to the target, and those held back for reordering");
    }

    private static Class<?> decoder(byte[] file) throws Exception {
        try (var reader = VideoReader.open(new CountingSource(file));
             var decoder = VideoDecoders.create(reader.track(), VideoDecoderOptions.defaults())) {
            return decoder.getClass();
        }
    }
}

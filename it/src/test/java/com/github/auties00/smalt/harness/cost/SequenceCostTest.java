package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.container.CountingSource;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Meter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Reading the pictures of a file one after the other: the last one costs what the first one does, however many lie
 * before it, and the file is read once.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: pictures one after the other")
class SequenceCostTest {
    private static final int SIZE = 160;

    private static final int FEW = 12;

    private static final int MANY = 48;

    /** What a reader may read again: the headers before the pictures, and the buffers around each. */
    private static final long HEADERS = 1L << 16;

    /** How the pictures are read. */
    private interface Reading {
        /** Reads the pictures in order and returns how many there were. */
        int read(MediaSource source) throws Exception;
    }

    private record Input(ImageFormat format, boolean pages, Reading reading) {
        byte[] file(int count) throws Exception {
            var out = new ByteArrayOutputStream();
            try (var sink = MediaSink.of(out)) {
                if (pages) {
                    try (var writer = Images.openPageWriter(format, sink)) {
                        for (var index = 0; index < count; index++) {
                            writer.write(ImageOps.toRgba(Streams.picture(SIZE, SIZE, index, 3)));
                        }
                        writer.finish();
                    }
                } else {
                    try (var writer = Images.openAnimationWriter(format, SIZE, SIZE, sink)) {
                        for (var index = 0; index < count; index++) {
                            writer.write(ImageOps.toRgba(Streams.picture(SIZE, SIZE, index, 3)), 40_000);
                        }
                        writer.finish();
                    }
                }
            }
            return out.toByteArray();
        }
    }

    private static int animation(MediaSource source) throws Exception {
        var count = 0;
        try (var reader = Images.openAnimation(source)) {
            while (reader.read() != null) {
                count++;
            }
        }
        return count;
    }

    private static int pages(MediaSource source) throws Exception {
        try (var reader = Images.openPages(source)) {
            for (var page = 0; page < reader.pageCount(); page++) {
                reader.read(page);
            }
            return reader.pageCount();
        }
    }

    private static List<Case<Input>> inputs() {
        var cases = new ArrayList<Case<Input>>();
        for (var format : ImageFormat.values()) {
            var name = format.name().toLowerCase(Locale.ROOT);
            if (Images.isAnimationEncodable(format)) {
                cases.add(new Case<>(name, "animation", new Input(format, false, SequenceCostTest::animation)));
            }
            if (Images.isPageEncodable(format)) {
                cases.add(new Case<>(name, "pages", new Input(format, true, SequenceCostTest::pages)));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("four times the pictures cost four times the work, and no byte is read twice")
    Stream<DynamicTest> sequence() throws Exception {
        return Check.of(SequenceCostTest.class).cases("image-sequence", inputs(), SequenceCostTest::sequence);
    }

    private static void sequence(Input input, CaseRun run) throws Exception {
        var few = input.file(FEW);
        var many = input.file(MANY);
        try (var meter = Meter.of(List.of())) {
            // the classes load, and build their tables, before anything is measured
            run.expect("count", input.reading().read(MediaSource.of(few)) == FEW, "not every picture is read");
            var costs = new long[2];
            for (var file : List.of(few, many)) {
                var source = new CountingSource(file);
                var count = file == few ? FEW : MANY;
                var cost = meter.measure(() -> run.expect("count", input.reading().read(source) == count, "not every picture is read"));
                costs[file == few ? 0 : 1] = cost.allocated();
                // GIF89a says nowhere how many pictures there are: they are counted first (cost-gif-probe in differences.tsv)
                var passes = input.format() == ImageFormat.GIF ? 2 : 1;
                run.atMost("bytes." + count, source.bytes, passes * file.length + HEADERS + 64L * 1024 * count / 8,
                        passes + " times the file, its headers again and 8 KiB around each picture");
            }
            // what is allocated for the file as a whole makes the few dearer, never the many: half more is room for buffers that grow
            run.atMost("allocated.growth", costs[1], costs[0] * MANY / FEW * 3 / 2, "four times what " + FEW
                    + " pictures take, and half as much again");
        }
        // what allocates nothing shows in the time of the processor alone: the least of several runs, in turns
        // the clock of Windows counts in 16 ms, so the short file is read until it takes ten of them
        var times = 4;
        while (times < 1024 && processor(input, few, times) < 160_000_000L) {
            times *= 2;
        }
        var least = new long[]{Long.MAX_VALUE, Long.MAX_VALUE};
        for (var round = 0; round < 5; round++) {
            least[0] = Math.min(least[0], processor(input, few, times) / times);
            least[1] = Math.min(least[1], processor(input, many, times / 4) / (times / 4));
        }
        run.atMost("processor.growth", least[1] / 1000, 2 * least[0] * MANY / FEW / 1000, "twice what four times " + FEW
                + " pictures take, in microseconds; a reader that begins again for each picture takes sixteen times as long");
    }

    /** Returns the nanoseconds of the processor that reading a file some times takes. */
    private static long processor(Input input, byte[] file, int times) throws Exception {
        var system = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        var before = system.getProcessCpuTime();
        for (var time = 0; time < times; time++) {
            input.reading().read(MediaSource.of(file));
        }
        return system.getProcessCpuTime() - before;
    }
}

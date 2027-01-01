package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.container.CountingSource;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Meter;
import com.github.auties00.smalt.testkit.harness.PacketTable;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What an audio seek reads and decodes, wherever it goes: enough for the target, never the track up to it.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: audio seeks")
public class AudioSeekCostTest {
    @TestFactory
    @DisplayName("a seek costs the media around its target, in a short and in a long file")
    Stream<DynamicTest> seeks() throws Exception {
        return Check.of(AudioSeekCostTest.class).cases("audio-seek", Samples.cases(Samples.audio()),
                AudioSeekCostTest::check);
    }

    private static void check(Samples.Sample sample, CaseRun run) throws Exception {
        var brief = Corpus.file(sample.seconds(Samples.SHORT));
        var extended = Corpus.file(sample.seconds(Samples.LONG));
        var briefTable = PacketTable.of(run, brief);
        var table = PacketTable.of(run, extended);
        var codec = Media.probe(brief).audio().orElseThrow().codec();
        // any other codec that lost its decoder is an error
        Skip.when(codec == Codec.MP2 && !AudioDecoders.isSupported(codec), "input:no-decoder", "Smalt decodes no MP2");
        Class<?> decoder;
        try (var reader = AudioReader.open(new CountingSource(Files.readAllBytes(brief)));
             var created = AudioDecoders.create(reader.track())) {
            decoder = created.getClass();
        }
        try (var meter = Meter.of(List.of(decoder))) {
            var pcm = sample.format().endsWith("/pcm");
            var linear = linear(meter, Files.readAllBytes(brief));
            run.measure("short.linear.packets", linear);
            if (!pcm) {
                // the counter sees what ffprobe lists: one packet of an information frame may be told apart
                run.expect("counter", Math.abs(linear - briefTable.count(0)) <= 1 + briefTable.count(0) / 100,
                        "a full decode counts " + linear + " packets, ffprobe " + briefTable.count(0));
            }
            // PCM has no packets of its own: the parsers choose how much one holds
            var perSecond = linear / briefTable.seconds();
            var packets = pcm ? (long) Math.ceil(perSecond * Budgets.SEEK_SECONDS)
                    : Budgets.seekPackets(table, 0, Budgets.SEEK_SECONDS);
            var container = Budgets.container(sample.format());
            var bytes = Budgets.seekBytes(container, table, Budgets.SEEK_SECONDS);
            var shortCosts = seek(meter, Files.readAllBytes(brief), briefTable.seconds());
            var longCosts = seek(meter, Files.readAllBytes(extended), table.seconds());
            run.measure("file.bytes", table.fileSize());
            run.measure("short.first.bytes", shortCosts.firstBytes);
            run.measure("short.first.packets", shortCosts.first.packets());
            Allocation.judge(sample, run, "audio-seek", List.of("first", "repeat"));
            run.atMost("open.bytes", longCosts.openBytes, Budgets.openBytes(container, table)
                    + table.mostBytes(Budgets.SEEK_SECONDS), "the headers, the index and the first block");
            run.atMost("first.bytes", longCosts.firstBytes, bytes, Budgets.SEEK_REASON);
            run.atMost("first.packets", longCosts.first.packets(), packets, Budgets.SEEK_REASON);
            run.atMost("repeat.bytes", longCosts.repeatBytes, bytes, Budgets.SEEK_REASON);
            run.atMost("repeat.packets", longCosts.repeat.packets(), packets, Budgets.SEEK_REASON);
            // where a format gives no other way than to read up to the target, that is done once and remembered
            run.atMost("once.bytes", longCosts.openBytes + longCosts.firstBytes + longCosts.repeatBytes,
                    table.fileSize() + Budgets.openBytes(container, table) + 2 * bytes,
                    "the file once through, to open it, for the first seek and for the second");
        }
    }

    /**
     * States what opening one sound file, seeking to a place, and seeking back may read.
     *
     * @param run the run
     * @param container the container, as {@link Samples} names it
     * @param file the file
     */
    public static void bytes(CaseRun run, String container, Path file) throws Exception {
        var table = PacketTable.of(run, file);
        var source = new CountingSource(Files.readAllBytes(file));
        run.measure("file.bytes", table.fileSize());
        var budget = Budgets.seekBytes(container, table, Budgets.SEEK_SECONDS);
        try (var reader = AudioReader.open(source)) {
            reader.read();
            run.atMost("open.bytes", source.bytes, Budgets.openBytes(container, table)
                    + table.mostBytes(Budgets.SEEK_SECONDS), "the headers, the index and the first block" + part(source, table));
            source.reset();
            reader.seek(Math.round(table.seconds() * 0.9e6));
            reader.read();
            run.atMost("first.bytes", source.bytes, budget, Budgets.SEEK_REASON + part(source, table));
            source.reset();
            reader.seek(Math.round(table.seconds() * 0.7e6));
            reader.read();
            run.atMost("repeat.bytes", source.bytes, budget, Budgets.SEEK_REASON + part(source, table));
        }
    }

    /** How much of the file was read, which tells a search through all of it from reading it more than once. */
    private static String part(CountingSource source, PacketTable table) {
        return ", " + 100 * source.bytes / table.fileSize() + " % of the file";
    }

    private static long linear(Meter meter, byte[] file) throws Exception {
        return meter.measure(() -> {
            try (var reader = AudioReader.open(new CountingSource(file))) {
                while (reader.read() != null) {
                    // counts only
                }
            }
        }).packets();
    }

    private record Costs(Meter.Cost open, long openBytes, Meter.Cost first, long firstBytes, Meter.Cost repeat,
                         long repeatBytes) {
    }

    /** Opens a file and reads a block, seeks to 90% of it, then back to 70%, reading a block after each. */
    private static Costs seek(Meter meter, byte[] file, double seconds) throws Exception {
        var source = new CountingSource(file);
        var readers = new AudioReader[1];
        try {
            var open = meter.measure(() -> {
                readers[0] = AudioReader.open(source);
                assertNotNull(readers[0].read());
            });
            var openBytes = source.bytes;
            source.reset();
            var first = meter.measure(() -> {
                readers[0].seek(Math.round(seconds * 0.9e6));
                assertNotNull(readers[0].read());
            });
            var firstBytes = source.bytes;
            source.reset();
            var repeat = meter.measure(() -> {
                readers[0].seek(Math.round(seconds * 0.7e6));
                assertNotNull(readers[0].read());
            });
            return new Costs(open, openBytes, first, firstBytes, repeat, source.bytes);
        } finally {
            if (readers[0] != null) {
                readers[0].close();
            }
        }
    }
}

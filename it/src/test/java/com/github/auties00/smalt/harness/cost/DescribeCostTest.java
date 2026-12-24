package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.metadata.TagWriteResult;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.container.CountingSource;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Meter;
import com.github.auties00.smalt.testkit.harness.PacketTable;
import com.github.auties00.smalt.testkit.harness.Samples;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What opening, probing and tagging a media file reads, writes and allocates: its headers and its index, not its media.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: opening, probing and tagging media files")
class DescribeCostTest {
    /**
     * What does not depend on the length of the file: buffers of the bytes that may be read outside the index, and a
     * decoder, some megabytes for HE-AAC, where only the first packets show what the header leaves out.
     */
    private static final long ALLOCATED = 8L << 20;

    private static List<Case<Samples.Sample>> samples() {
        return Stream.concat(Samples.cases(Samples.audio()).stream(), Samples.cases(Samples.video()).stream()).toList();
    }

    @TestFactory
    @DisplayName("opening a file reads its headers and index")
    Stream<DynamicTest> open() throws Exception {
        return Check.of(DescribeCostTest.class).cases("open", samples(), (sample, run) -> describe(sample, run,
                source -> Containers.openDemuxer(source).close()));
    }

    @TestFactory
    @DisplayName("probing a file reads its headers and index")
    Stream<DynamicTest> probe() throws Exception {
        return Check.of(DescribeCostTest.class).cases("probe", samples(), (sample, run) -> describe(sample, run,
                Media::probe));
    }

    @TestFactory
    @DisplayName("reading the tags of a file reads its headers and index")
    Stream<DynamicTest> tags() throws Exception {
        return Check.of(DescribeCostTest.class).cases("read-tags", samples(), (sample, run) ->
                describe(sample, run, TagEditor::read));
    }

    @TestFactory
    @DisplayName("writing tags copies the media once without holding it, and a write in place leaves it alone")
    Stream<DynamicTest> edits() throws Exception {
        return Check.of(DescribeCostTest.class).cases("write-tags", samples(), DescribeCostTest::edit);
    }

    private static void write(MediaSource source) throws Exception {
        TagEditor.write(source, MediaSink.of(OutputStream.nullOutputStream()), title("A title"),
                TagWriteOptions.defaults());
    }

    private static MediaTags title(String title) {
        return MediaTags.builder().set(StandardTag.TITLE, title).build();
    }

    private static void describe(Samples.Sample sample, CaseRun run, Throwing.Consumer<MediaSource> operation)
            throws Exception {
        var container = Budgets.container(sample.format());
        var grown = 0L;
        try (var meter = Meter.of(List.of())) {
            // the classes load, and build their tables, before anything is measured
            operation.accept(new CountingSource(Files.readAllBytes(Corpus.file(sample.seconds(Samples.SHORT)))));
            for (var seconds : new int[]{Samples.SHORT, Samples.LONG}) {
                var path = Corpus.file(sample.seconds(seconds));
                var table = PacketTable.of(run, path);
                var source = new CountingSource(Files.readAllBytes(path));
                var cost = meter.measure(() -> operation.accept(source));
                var name = seconds == Samples.SHORT ? "short" : "long";
                run.measure(name + ".file", table.fileSize());
                run.atMost(name + ".bytes", source.bytes, Budgets.openBytes(container, table),
                        "the headers and the index, and windows at the head and the tail");
                run.atMost(name + ".allocated", cost.allocated(), ALLOCATED + Budgets.indexAllocation(table),
                        "the index, read and unpacked, and buffers");
                if (seconds == Samples.SHORT) {
                    grown = cost.allocated() - Budgets.indexAllocation(table);
                } else {
                    // a parser that holds the media grows by its bytes, which the fixed part above could hide
                    run.atMost("growth.allocated", cost.allocated() - Budgets.indexAllocation(table) - grown,
                            table.fileSize() / 10,
                            "a tenth of the file, beyond what its index takes and what the short file needs");
                }
            }
        }
    }

    private static void edit(Samples.Sample sample, CaseRun run) throws Exception {
        var container = Budgets.container(sample.format());
        var brief = (PacketTable) null;
        var held = 0L;
        try (var meter = Meter.of(List.of())) {
            // the classes load, and build their tables, before anything is measured
            write(new CountingSource(Files.readAllBytes(Corpus.file(sample.seconds(Samples.SHORT)))));
            for (var seconds : new int[]{Samples.SHORT, Samples.LONG}) {
                var path = Corpus.file(sample.seconds(seconds));
                var table = PacketTable.of(run, path);
                var name = seconds == Samples.SHORT ? "short" : "long";
                var source = new CountingSource(Files.readAllBytes(path));
                var copy = meter.measure(() -> write(source));
                run.measure(name + ".file", table.fileSize());
                run.atMost(name + ".copy.bytes", source.bytes, table.fileSize()
                        + 2 * Budgets.openBytes(container, table),
                        "the file once, and its headers and index before");
                run.atMost(name + ".copy.allocated", copy.allocated(), 2 * (ALLOCATED + Budgets.indexAllocation(table)),
                        "the index, read, changed and written, and buffers");
                if (brief == null) {
                    brief = table;
                    held = copy.allocated();
                } else {
                    // the index is read once and written once
                    run.atMost("growth.copy.allocated", copy.allocated() - held, Budgets.growth(brief, table)
                            + Budgets.indexAllocation(table), Budgets.GROWTH_REASON);
                }

                var edited = Scratch.directory("harness-cost").resolve("edit-" + path.getFileName());
                Files.copy(path, edited, StandardCopyOption.REPLACE_EXISTING);
                try {
                    TagEditor.write(edited, title("A title"));
                    var result = new TagWriteResult[1];
                    var place = meter.measure(() -> result[0] = TagEditor.write(edited, title("B title")));
                    assertEquals("B title", TagEditor.read(edited).get(StandardTag.TITLE).orElseThrow());
                    run.measure(name + ".second", result[0].name());
                    run.expect(name + ".in-place", result[0] == TagWriteResult.IN_PLACE, "a title of the same length"
                            + " over the one just written ends as " + result[0]);
                    run.atMost(name + ".in-place.written", place.fileWritten(), Budgets.openBytes(container, table),
                            "the metadata, and an index beside it");
                    run.atMost(name + ".in-place.read", place.fileRead(), 2 * Budgets.openBytes(container, table),
                            "the headers and the index, to plan and to write");
                } finally {
                    Files.deleteIfExists(edited);
                }
            }
        }
    }
}

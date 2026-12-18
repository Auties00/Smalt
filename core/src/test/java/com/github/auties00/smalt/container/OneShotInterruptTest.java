package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedSink;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one-shot writers (a remux, a tag edit, a transcode): a call that an interrupt ends with
 * {@link InterruptedException} leaves a seekable sink as it was before the call, so the call made again writes the
 * file of an uninterrupted run; a sink that cannot seek keeps only bytes of that file.
 */
final class OneShotInterruptTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    /**
     * What the sink holds before the call, which the call must leave in place.
     */
    private static final byte[] HEAD = {'h', 'e', 'a', 'd'};

    private static final int MOST_POINTS = 40;

    static Stream<Arguments> calls() {
        Throwing.Consumer<MediaSink> mkv = sink -> Mp4Remuxer.remux(source("matroska/h264-opus.mkv"), sink);
        Throwing.Consumer<MediaSink> mp4 = sink -> Mp4Remuxer.remux(source("mp4/ambisonic-aac.mp4"), sink);
        Throwing.Consumer<MediaSink> tags = sink -> TagEditor.write(source("mp3/cbr.mp3"), sink,
                MediaTags.builder().set(StandardTag.TITLE, "interrupted").build(), TagWriteOptions.defaults());
        Throwing.Consumer<MediaSink> transcode = sink -> Transcoder.transcode(source("matroska/h264-opus.mkv"), sink,
                TranscodeOptions.remux(OutputContainer.MP4));
        return Stream.of(Arguments.of("remux of Matroska", mkv), Arguments.of("remux of MP4", mp4),
                Arguments.of("tag edit of MP3", tags), Arguments.of("transcode by remux", transcode));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("calls")
    @DisplayName("An interrupted one-shot write leaves a seekable sink as it was, and the call made again works")
    void interrupted(String name, Throwing.Consumer<MediaSink> call) throws Exception {
        var expected = run(call);
        var counter = new InterruptedSink(MediaSink.memory(), true);
        call.accept(counter);
        var total = counter.calls();
        var step = Math.max(1, total / MOST_POINTS);
        for (var seekable : new boolean[]{true, false}) {
            for (var point = 1; point <= total; point += step) {
                for (var moment : InterruptedSink.Moment.values()) {
                    var label = name + (seekable ? ", seekable" : ", stream") + ", call " + point + " of " + total
                            + " interrupted " + moment;
                    var memory = MediaSink.memory();
                    memory.write(HEAD);
                    var sink = new InterruptedSink(memory, seekable);
                    sink.arm(point, 1, moment);
                    try {
                        call.accept(sink);
                        Thread.interrupted();
                        assertArrayEquals(concat(HEAD, expected), memory.toByteArray(), label + ": completed");
                        continue;
                    } catch (InterruptedException interrupt) {
                        assertFalse(Thread.currentThread().isInterrupted(), label + ": the status is set after the throw");
                    } finally {
                        Thread.interrupted();
                    }
                    var held = memory.toByteArray();
                    if (!seekable) {
                        // what a stream took cannot be taken back, but it is a part of the file
                        assertArrayEquals(concat(HEAD, Arrays.copyOf(expected, held.length - HEAD.length)), held,
                                label + ": the bytes a stream kept");
                        continue;
                    }
                    assertArrayEquals(HEAD, held, label + ": the sink after the interrupt");
                    call.accept(sink);
                    assertArrayEquals(concat(HEAD, expected), memory.toByteArray(), label + ": made again");
                }
            }
        }
    }

    @Test
    @DisplayName("An interrupted transcode to a file leaves the file as it was")
    void file() throws Exception {
        var directory = Files.createTempDirectory(Path.of("target"), "one-shot");
        var output = directory.resolve("out.mp4");
        Files.write(output, HEAD);
        Thread.currentThread().interrupt();
        try {
            Transcoder.transcode(SAMPLES.resolve("matroska/h264-opus.mkv"), output,
                    TranscodeOptions.remux(OutputContainer.MP4));
        } catch (InterruptedException expected) {
            // the call had no effect
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(HEAD, Files.readAllBytes(output));
        try (var files = Files.list(directory)) {
            assertTrue(files.allMatch(output::equals), "no file is left beside the output");
        }
        Transcoder.transcode(SAMPLES.resolve("matroska/h264-opus.mkv"), output,
                TranscodeOptions.remux(OutputContainer.MP4));
        assertArrayEquals(run(sink -> Transcoder.transcode(source("matroska/h264-opus.mkv"), sink,
                TranscodeOptions.remux(OutputContainer.MP4))), Files.readAllBytes(output));
    }

    private static byte[] run(Throwing.Consumer<MediaSink> call) throws Exception {
        ByteArrayMediaSink memory = MediaSink.memory();
        call.accept(memory);
        return memory.toByteArray();
    }

    private static MediaSource source(String name) throws Exception {
        return MediaSource.of(Files.readAllBytes(SAMPLES.resolve(name)));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        var joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }
}

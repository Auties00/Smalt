package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.image.AnimationSeeks;
import com.github.auties00.smalt.testkit.io.InterruptedReaders;
import com.github.auties00.smalt.testkit.io.SimulatedSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the readers to their interrupt rule: once a call of a {@link Demuxer}, an {@link AudioReader}, a
 * {@link VideoReader}, an animation reader or a page reader ended with {@link InterruptedException}, whether it waited
 * for its source or decoded, every later call that reads or seeks throws {@link IllegalStateException}, what the reader
 * already holds is still returned, and the reader closes.
 */
@DisplayName("interrupt contract of the readers")
class ReaderInterruptContractTest {
    private static final int FRAMES = 6;

    @AfterEach
    void clear() {
        ParallelBands.disarm();
        Thread.interrupted();
    }

    private static SimulatedSource source(byte[] data) {
        // reads cut to random sizes, so that a reader that buffers its input still waits for the source while it reads
        return SimulatedSource.of(data, true, SimulatedSource.Chunking.RANDOM, 3);
    }

    private static Throwing.Supplier<Object> once(Throwing.Runnable call) {
        return () -> {
            call.run();
            return null;
        };
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("an interrupted animation reader is unusable")
    void animation(ImageFormat format) throws Exception {
        if (!Images.isAnimationEncodable(format)) {
            return;
        }
        var sink = MediaSink.memory();
        try (var writer = Images.openAnimationWriter(format, 128, 96, sink)) {
            for (var frame = 0; frame < FRAMES; frame++) {
                writer.write(ImageOps.toRgba(Streams.picture(128, 96, frame, 7)), 50_000);
            }
            writer.finish();
        }
        for (var bySource : new boolean[]{true, false}) {
            for (var seek : new boolean[]{false, true}) {
                var source = source(sink.toByteArray());
                try (var reader = Images.openAnimation(source)) {
                    if (seek && !reader.isSeekable()) {
                        continue;
                    }
                    reader.read();
                    var interrupted = InterruptedReaders.check(format + (seek ? " seek" : " read"),
                            bySource ? source::interruptNextRead : () -> Thread.currentThread().interrupt(),
                            seek ? once(() -> reader.seek(50_000L * (FRAMES - 1))) : reader::read,
                            reader::read, reader::read);
                    if (reader.isSeekable() && interrupted) {
                        assertEquals(IllegalStateException.class, failure(() -> reader.seek(0)));
                    }
                    source.disarm();
                    assertEquals(128, reader.width());
                    assertTrue(bySource || interrupted, format + " reads and seeks check the interrupt status");
                }
                assertEquals(0, source.closes(), "the source is the caller's");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("an interrupt inside a frame ends the animation reader, and another reader gives every frame")
    void insideFrame(ImageFormat format) throws Exception {
        if (!Images.isAnimationEncodable(format)) {
            return;
        }
        var sink = MediaSink.memory();
        try (var writer = Images.openAnimationWriter(format, 512, 384, sink)) {
            for (var frame = 0; frame < 3; frame++) {
                writer.write(ImageOps.toRgba(Streams.picture(512, 384, frame, 7)), 50_000);
            }
            writer.finish();
        }
        var file = sink.toByteArray();
        List<AnimationSeeks.Frame> expected;
        int checks;
        ParallelBands.interruptAt(Integer.MAX_VALUE);
        try (var reader = Images.openAnimation(MediaSource.of(file))) {
            expected = AnimationSeeks.sequential(reader);
        } finally {
            checks = Integer.MAX_VALUE - ParallelBands.disarm();
        }
        // one check starts each of the four reads
        assertTrue(checks > 4, format + " checks " + checks + " times");
        for (var point = 1; point <= checks; point += Math.max(1, checks / 12)) {
            var armed = point;
            try (var reader = Images.openAnimation(MediaSource.of(file))) {
                InterruptedReaders.check(format + " at check " + point, () -> ParallelBands.interruptAt(armed),
                        reader::read, reader::read, () -> reader.seek(0));
            } finally {
                ParallelBands.disarm();
            }
        }
        try (var reader = Images.openAnimation(MediaSource.of(file))) {
            var frames = AnimationSeeks.sequential(reader);
            assertEquals(expected.size(), frames.size());
            for (var index = 0; index < frames.size(); index++) {
                assertEquals(expected.get(index).timestamp(), frames.get(index).timestamp());
                assertTrue(Objects.deepEquals(expected.get(index).pixels(), frames.get(index).pixels()),
                        format + " frame " + index);
            }
        }
    }

    private static Class<?> failure(Throwing.Runnable call) throws Exception {
        try {
            call.run();
            return null;
        } catch (RuntimeException failure) {
            return failure.getClass();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("an interrupted page reader is unusable")
    void pages(ImageFormat format) throws Exception {
        if (!Images.isEncodable(format) || !Images.isDecodable(format)) {
            return;
        }
        var file = Images.encode(Streams.picture(128, 96, 0, 7), format, ImageEncoderOptions.defaults());
        for (var bySource : new boolean[]{true, false}) {
            for (var probe : new boolean[]{false, true}) {
                var source = source(file);
                try (var reader = Images.openPages(source)) {
                    var interrupted = InterruptedReaders.check(format + (probe ? " probe" : " read"),
                            bySource ? source::interruptNextRead : () -> Thread.currentThread().interrupt(),
                            once(probe ? () -> reader.probe(0) : () -> reader.read(0)),
                            () -> reader.read(0), () -> reader.probe(0));
                    source.disarm();
                    assertEquals(1, reader.pageCount());
                    assertTrue(bySource || interrupted, format + " reads and probes check the interrupt status");
                }
                assertEquals(0, source.closes(), "the source is the caller's");
            }
        }
    }

    @Test
    @DisplayName("an interrupted demuxer, audio reader and video reader is unusable")
    void streams() throws Exception {
        var video = Catalog.stream(OutputContainer.MP4, Codec.H264);
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(OutputContainer.MP4, sink)) {
            muxer.addTrack(video.track());
            for (var packet : video.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        var movie = sink.toByteArray();
        var source = source(movie);
        try (var demuxer = Containers.openDemuxer(source)) {
            assertTrue(InterruptedReaders.check("demuxer", source::interruptNextRead, demuxer::read, demuxer::read,
                    () -> demuxer.seek(0)));
            assertFalse(demuxer.tracks().isEmpty());
        }
        for (var bySource : new boolean[]{true, false}) {
            var frames = source(movie);
            try (var reader = VideoReader.open(frames)) {
                assertTrue(InterruptedReaders.check("video reader",
                        bySource ? frames::interruptNextRead : () -> Thread.currentThread().interrupt(), reader::read,
                        reader::read, () -> reader.seek(0), reader::durationMicros));
                assertEquals(Codec.H264, reader.track().codec());
            }
        }
        var audio = Catalog.stream(OutputContainer.OGG, Codec.OPUS);
        var opus = MediaSink.memory();
        try (var muxer = Containers.openMuxer(OutputContainer.OGG, opus)) {
            muxer.addTrack(audio.track());
            for (var packet : audio.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        for (var seek : List.of(false, true)) {
            var samples = source(opus.toByteArray());
            try (var reader = AudioReader.open(samples)) {
                assertTrue(InterruptedReaders.check("audio reader", () -> Thread.currentThread().interrupt(),
                        seek ? once(() -> {
                            reader.seek(100_000);
                            reader.read();
                        }) : reader::read, reader::read, () -> reader.seek(0), reader::durationMicros));
                assertEquals(Codec.OPUS, reader.track().codec());
            }
        }
    }
}

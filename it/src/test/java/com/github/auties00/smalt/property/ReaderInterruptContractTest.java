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
import com.github.auties00.smalt.testkit.container.ReaderAsserts;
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

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Holds the readers to their interrupt rule: a call of a {@link Demuxer}, an {@link AudioReader}, a
 * {@link VideoReader}, an animation reader or a page reader that ended with {@link InterruptedException}, whether it
 * waited for its source or decoded, had no effect: made again it returns what an uninterrupted run returns, and any other
 * call works as if it had never been made.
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

    private static List<InterruptedReaders.Interrupter> interrupters(SimulatedSource source) {
        return List.of(InterruptedReaders.reads(source), InterruptedReaders.checks());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("an animation reader goes on after an interrupt")
    void animation(ImageFormat format) throws Exception {
        if (!Images.isAnimationEncodable(format)) {
            return;
        }
        // the larger canvas is decoded in several units a frame
        for (var width : new int[]{128, 512}) {
            var height = width * 3 / 4;
            var sink = MediaSink.memory();
            try (var writer = Images.openAnimationWriter(format, width, height, sink)) {
                for (var frame = 0; frame < (width == 128 ? FRAMES : 3); frame++) {
                    writer.write(ImageOps.toRgba(Streams.picture(width, height, frame, 7)), 50_000);
                }
                writer.finish();
            }
            var source = source(sink.toByteArray());
            for (var interrupter : interrupters(source)) {
                try (var plain = Images.openAnimation(MediaSource.of(sink.toByteArray()));
                     var reader = Images.openAnimation(source)) {
                    AnimationSeeks.assertRetries(plain, reader, interrupter, 4);
                }
                assertEquals(0, source.closes(), "the source is the caller's");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("a page reader goes on after an interrupt")
    void pages(ImageFormat format) throws Exception {
        if (!Images.isEncodable(format) || !Images.isDecodable(format)) {
            return;
        }
        var file = Images.encode(Streams.picture(128, 96, 0, 7), format, ImageEncoderOptions.defaults());
        var source = source(file);
        for (var interrupter : interrupters(source)) {
            try (var plain = Images.openPages(MediaSource.of(file)); var reader = Images.openPages(source)) {
                InterruptedReaders.assertRetries(plain, reader, interrupter);
            }
            assertEquals(0, source.closes(), "the source is the caller's");
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("a page over a stream that is read once is read again after an interrupt")
    void pageOfStream(ImageFormat format) throws Exception {
        if (!Images.isEncodable(format) || !Images.isDecodable(format)) {
            return;
        }
        var file = Images.encode(Streams.picture(512, 384, 0, 7), format, ImageEncoderOptions.defaults());
        try (var plain = Images.openPages(MediaSource.of(file));
             var stream = MediaSource.of(new ByteArrayInputStream(file), file.length);
             var reader = Images.openPages(stream)) {
            InterruptedReaders.assertRetries(plain, reader, InterruptedReaders.checks());
        }
    }

    private static byte[] mux(OutputContainer container, Codec codec) throws Exception {
        var stream = Catalog.stream(container, codec);
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(container, sink)) {
            muxer.addTrack(stream.track());
            for (var packet : stream.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    @Test
    @DisplayName("a demuxer goes on after an interrupt")
    void demuxer() throws Exception {
        var movie = mux(OutputContainer.MP4, Codec.H264);
        var source = source(movie);
        try (var plain = Containers.openDemuxer(MediaSource.of(movie)); var demuxer = Containers.openDemuxer(source)) {
            InterruptedReaders.assertRetries(plain, demuxer, InterruptedReaders.reads(source), 5);
            assertEquals(plain.tracks(), demuxer.tracks());
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Codec.class, names = {"H264", "HEVC", "AV1", "VP9"})
    @DisplayName("a video reader goes on after an interrupt")
    void video(Codec codec) throws Exception {
        var movie = mux(OutputContainer.MP4, codec);
        var source = source(movie);
        for (var interrupter : interrupters(source)) {
            try (var plain = VideoReader.open(MediaSource.of(movie)); var reader = VideoReader.open(source)) {
                InterruptedReaders.assertRetries(ReaderAsserts.stream(plain), ReaderAsserts.stream(reader), interrupter,
                        plain.durationMicros());
                assertEquals(codec, reader.track().codec());
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Codec.class, names = {"OPUS", "FLAC", "VORBIS"})
    @DisplayName("an audio reader goes on after an interrupt")
    void audio(Codec codec) throws Exception {
        var file = mux(OutputContainer.OGG, codec);
        var source = source(file);
        for (var interrupter : interrupters(source)) {
            try (var plain = AudioReader.open(MediaSource.of(file)); var reader = AudioReader.open(source)) {
                InterruptedReaders.assertRetries(ReaderAsserts.stream(plain), ReaderAsserts.stream(reader), interrupter,
                        plain.durationMicros());
                assertEquals(codec, reader.track().codec());
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Codec.class, names = {"OPUS", "FLAC", "VORBIS"})
    @DisplayName("an audio reader of a stream read once goes on after an interrupted forward seek")
    void audioReadOnce(Codec codec) throws Exception {
        var file = mux(OutputContainer.OGG, codec);
        var interrupter = InterruptedReaders.checks();
        try (var plain = AudioReader.open(MediaSource.of(new ByteArrayInputStream(file), file.length));
             var reader = AudioReader.open(MediaSource.of(new ByteArrayInputStream(file), file.length))) {
            var expected = ReaderAsserts.stream(plain);
            var actual = ReaderAsserts.stream(reader);
            var span = plain.durationMicros();
            assertEquals(expected.read(), actual.read(), "first block");
            for (var index = 1; index <= 3; index++) {
                var target = span * index / 4;
                // the seek reads on from the decoder in use, as the stream no longer holds the bytes before it
                expected.seek(target);
                InterruptedReaders.insist("seek to " + target, interrupter, () -> {
                    actual.seek(target);
                    return target;
                });
                for (var block = 0; block < 4; block++) {
                    assertEquals(expected.read(), actual.read(), "block " + block + " after a seek to " + target);
                }
            }
        }
    }
}

package com.github.auties00.smalt.property;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.loudness.Loudness;
import com.github.auties00.smalt.audio.loudness.LoudnessNormalization;
import com.github.auties00.smalt.audio.loudness.ReplayGainScanner;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.jpeg.JpegTransforms;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.preview.Thumbnail;
import com.github.auties00.smalt.preview.Thumbnails;
import com.github.auties00.smalt.preview.Waveform;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the methods that take a whole file in memory to the interrupt contract: each throws
 * {@link InterruptedException} with the status clear when its thread is interrupted, at its start and at every unit of
 * its work, leaves the bytes it was given alone, and gives the same result when it is called again.
 */
@DisplayName("interrupt contract of the methods over memory")
class MemoryInterruptContractTest {
    /**
     * The interrupt points tried per method.
     */
    private static final int POINTS = 24;

    /**
     * A method over memory.
     *
     * @param name the name
     * @param file its input
     * @param call the call, whose result compares by value
     */
    record Case(String name, byte[] file, Throwing.Supplier<Object> call) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static byte[] mux(OutputContainer container, Streams.Encoded... streams) throws Exception {
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(container, sink)) {
            for (var stream : streams) {
                muxer.addTrack(stream.track());
            }
            for (var stream : streams) {
                for (var packet : stream.packets()) {
                    muxer.writePacket(packet);
                }
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static Object describe(Thumbnail thumbnail) {
        return List.of(thumbnail.timestampMicros(), thumbnail.picture().width(), thumbnail.picture().height(),
                Arrays.hashCode(thumbnail.picture().pixels()));
    }

    static List<Case> cases() throws Exception {
        var movie = mux(OutputContainer.MP4, Streams.video(Codec.H264, 320, 240, 20, builder -> builder.threads(1)));
        var song = mux(OutputContainer.OGG, Streams.audio(Codec.OPUS, ChannelLayout.STEREO, 48_000, 4 * 48_000,
                builder -> builder));
        var photo = Images.encode(Streams.picture(1024, 768, 3, 11), ImageFormat.JPEG, ImageEncoderOptions.defaults());
        var text = new StringBuilder();
        for (var cue = 0; cue < 2000; cue++) {
            text.append(cue + 1).append("\n00:%02d:%02d,000 --> 00:%02d:%02d,500\nline %d\n\n".formatted(cue / 60,
                    cue % 60, cue / 60, cue % 60, cue));
        }
        var cues = text.toString().getBytes(StandardCharsets.UTF_8);
        var tags = MediaTags.builder().set(StandardTag.TITLE, "Title").build();
        var cases = new ArrayList<Case>();
        cases.add(new Case("Media.probe", movie, () -> Media.probe(movie).toString()));
        cases.add(new Case("Images.probe", photo, () -> Images.probe(photo).toString()));
        cases.add(new Case("Images.decode", photo, () -> {
            var picture = Images.decode(photo).picture();
            return picture.width() + "x" + picture.height();
        }));
        cases.add(new Case("JpegTransforms.progressive", photo,
                () -> Arrays.hashCode(JpegTransforms.progressive(MediaSource.of(photo)))));
        cases.add(new Case("TagEditor.read", movie, () -> TagEditor.read(movie).toString()));
        cases.add(new Case("TagEditor.write", movie,
                () -> Arrays.hashCode(TagEditor.write(movie, tags, TagWriteOptions.defaults()))));
        cases.add(new Case("TagEditor.stripLocation", movie,
                () -> Arrays.hashCode(TagEditor.stripLocation(movie, TagWriteOptions.defaults()))));
        cases.add(new Case("Thumbnails.at", movie, () -> describe(Thumbnails.at(movie, 600_000))));
        cases.add(new Case("Thumbnails.evenly", movie, () -> Thumbnails.evenly(movie, 4).stream()
                .map(MemoryInterruptContractTest::describe).toList()));
        cases.add(new Case("Waveform.measure", song, () -> {
            var waveform = Waveform.measure(song);
            return List.of(waveform.frames(), Arrays.hashCode(waveform.minimums()),
                    Arrays.hashCode(waveform.maximums()));
        }));
        cases.add(new Case("Loudness.measure", song, () -> Loudness.measure(song).toString()));
        cases.add(new Case("Loudness.normalizationGainDb", song,
                () -> Loudness.normalizationGainDb(song, LoudnessNormalization.ebuR128())));
        cases.add(new Case("Loudness.detectSilence", song, () -> Loudness.detectSilence(song)));
        cases.add(new Case("Subtitles.read", cues, () -> Subtitles.read(cues)));
        // the forms over a source, given one in memory
        var source = MediaSource.of(movie);
        cases.add(new Case("TagEditor.read of a source", movie, () -> TagEditor.read(source).toString()));
        cases.add(new Case("Media.probe of a source", movie, () -> Media.probe(source).toString()));
        cases.add(new Case("Mp4Remuxer.isFastStart", movie, () -> Mp4Remuxer.isFastStart(movie)));
        cases.add(new Case("Mp4Remuxer.remux", movie, () -> {
            var sink = MediaSink.memory();
            Mp4Remuxer.remux(source, sink);
            return Arrays.hashCode(sink.toByteArray());
        }));
        cases.add(new Case("Containers.openDemuxer", movie, () -> {
            try (var demuxer = Containers.openDemuxer(source)) {
                return demuxer.tracks().size();
            }
        }));
        cases.add(new Case("VideoReader.open", movie, () -> {
            try (var reader = VideoReader.open(source)) {
                return reader.track().id();
            }
        }));
        cases.add(new Case("AudioReader.open", song, () -> {
            try (var reader = AudioReader.open(MediaSource.of(song))) {
                return reader.track().id();
            }
        }));
        cases.add(new Case("Images.openPages", photo, () -> {
            try (var reader = Images.openPages(MediaSource.of(photo))) {
                return reader.pageCount();
            }
        }));
        // one scanner for every call: an interrupted call adds no track
        var scanner = new ReplayGainScanner();
        cases.add(new Case("ReplayGainScanner.addTrack", song, () -> {
            var before = scanner.trackCount();
            try {
                var gain = scanner.addTrack(song);
                assertEquals(before + 1, scanner.trackCount());
                return gain.trackGainDb() + " " + gain.trackPeak();
            } catch (InterruptedException interrupted) {
                assertEquals(before, scanner.trackCount(), "an interrupted call adds no track");
                throw interrupted;
            }
        }));
        return cases;
    }

    @AfterEach
    void disarm() {
        ParallelBands.disarm();
        Thread.interrupted();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call throws and a new one gives the same result")
    void interrupted(Case input) throws Exception {
        var copy = input.file.clone();
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, input.call::get, input + " checks at its start");
        assertFalse(Thread.currentThread().isInterrupted());
        ParallelBands.interruptAt(Integer.MAX_VALUE);
        Object expected;
        int checks;
        try {
            expected = input.call.get();
        } finally {
            checks = Integer.MAX_VALUE - ParallelBands.disarm();
        }
        assertTrue(checks >= 1, input + " checks " + checks + " times");
        for (var index = 0; index < Math.min(checks, POINTS); index++) {
            var point = 1 + (int) ((long) index * checks / Math.min(checks, POINTS));
            ParallelBands.interruptAt(point);
            try {
                // the helpers of the pool take some units, so the calling thread may check fewer times than counted
                assertTrue(Objects.equals(expected, input.call.get()), input + " completed at check " + point);
            } catch (InterruptedException _) {
                assertFalse(Thread.currentThread().isInterrupted());
                TimedInterrupts.assertIdle(input.name);
            } finally {
                ParallelBands.disarm();
            }
            assertEquals(expected, input.call.get(), input + " after check " + point);
        }
        assertArrayEquals(copy, input.file, "the input is untouched");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("a call answers the interrupt of another thread")
    void anotherThread(Case input) throws Exception {
        var calls = new TimedInterrupts(input.name, 67, 24, false);
        calls.measure().call(input.call);
        var expected = calls.measure().call(input.call);
        for (var round = 0; round < 12; round++) {
            assertEquals(expected, calls.interrupt().call(input.call), input.name);
        }
        calls.answer(expected, input.call);
        calls.report();
    }
}

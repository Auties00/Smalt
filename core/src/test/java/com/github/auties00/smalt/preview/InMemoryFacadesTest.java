package com.github.auties00.smalt.preview;

import com.github.auties00.smalt.audio.loudness.Loudness;
import com.github.auties00.smalt.audio.loudness.LoudnessMeterOptions;
import com.github.auties00.smalt.audio.loudness.LoudnessNormalization;
import com.github.auties00.smalt.audio.loudness.LoudnessStats;
import com.github.auties00.smalt.audio.loudness.ReplayGain;
import com.github.auties00.smalt.audio.loudness.ReplayGainScanner;
import com.github.auties00.smalt.audio.loudness.SilenceDetectorOptions;
import com.github.auties00.smalt.audio.loudness.SilenceRange;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.BitmapCue;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleReaderOptions;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the {@code byte[]} forms of the entry points that read their whole input within the call: loudness,
 * silence and ReplayGain, waveforms, thumbnails, subtitles and the fast-start check. Each call goes through a helper
 * whose {@code throws} clause names only {@link MediaException} (or nothing), which proves at compile time that the
 * in-memory path declares neither {@link java.io.IOException} nor {@link InterruptedException}; each result is
 * compared with the one of the {@link MediaSource} path, an input cut short fails as {@link MediaException.Malformed}
 * where the source path fails, and a presentation of many files (HLS, DASH) is refused.
 */
@DisplayName("whole-input entry points in memory")
class InMemoryFacadesTest {
    /** An HLS media playlist, which names other files. */
    private static final byte[] PLAYLIST = ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\n"
            + "segment0.ts\n#EXT-X-ENDLIST\n").getBytes(StandardCharsets.US_ASCII);

    /** A SubRip file of two cues. */
    private static final byte[] SUBRIP = ("1\n00:00:01,000 --> 00:00:02,500\nHello\n\n2\n00:00:03,000 --> "
            + "00:00:04,000\nWorld\n\n").getBytes(StandardCharsets.UTF_8);

    private static LoudnessStats measureInMemory(byte[] data) throws MediaException, InterruptedException {
        return Loudness.measure(data);
    }

    private static LoudnessStats measureInMemory(byte[] data, LoudnessMeterOptions options) throws MediaException, InterruptedException {
        return Loudness.measure(data, options);
    }

    private static double gainInMemory(byte[] data, LoudnessNormalization normalization) throws MediaException, InterruptedException {
        return Loudness.normalizationGainDb(data, normalization);
    }

    private static List<SilenceRange> silenceInMemory(byte[] data) throws MediaException, InterruptedException {
        return Loudness.detectSilence(data);
    }

    private static List<SilenceRange> silenceInMemory(byte[] data, SilenceDetectorOptions options)
            throws MediaException, InterruptedException {
        return Loudness.detectSilence(data, options);
    }

    private static ReplayGain replayGainInMemory(ReplayGainScanner scanner, byte[] data) throws MediaException, InterruptedException {
        return scanner.addTrack(data);
    }

    private static Waveform waveformInMemory(byte[] data) throws MediaException, InterruptedException {
        return Waveform.measure(data);
    }

    private static Waveform waveformInMemory(byte[] data, WaveformOptions options) throws MediaException, InterruptedException {
        return Waveform.measure(data, options);
    }

    private static Thumbnail thumbnailInMemory(byte[] data, long micros) throws MediaException, InterruptedException {
        return Thumbnails.at(data, micros);
    }

    private static Thumbnail thumbnailInMemory(byte[] data, long micros, ThumbnailOptions options)
            throws MediaException, InterruptedException {
        return Thumbnails.at(data, micros, options);
    }

    private static List<Thumbnail> evenlyInMemory(byte[] data, int count) throws MediaException, InterruptedException {
        return Thumbnails.evenly(data, count);
    }

    private static List<Thumbnail> evenlyInMemory(byte[] data, int count, ThumbnailOptions options)
            throws MediaException, InterruptedException {
        return Thumbnails.evenly(data, count, options);
    }

    private static List<SubtitleCue> cuesInMemory(byte[] data) throws MediaException, InterruptedException {
        return Subtitles.read(data);
    }

    private static List<SubtitleCue> cuesInMemory(byte[] data, SubtitleReaderOptions options) throws MediaException, InterruptedException {
        return Subtitles.read(data, options);
    }

    private static List<BitmapCue> bitmapsInMemory(byte[] data) throws MediaException, InterruptedException {
        return Subtitles.readBitmaps(data);
    }

    private static List<BitmapCue> bitmapsInMemory(byte[] data, SubtitleReaderOptions options)
            throws MediaException, InterruptedException {
        return Subtitles.readBitmaps(data, options);
    }

    private static boolean fastStartInMemory(byte[] data) throws InterruptedException {
        return Mp4Remuxer.isFastStart(data);
    }

    /** A Matroska file of three 16x8 YUV 4:2:0 frames at 25 frames per second, each a flat shade. */
    private static byte[] rawVideo() throws Exception {
        var format = RawVideoFormat.of(RawPixelFormat.YUV420P);
        var track = VideoTrack.builder().id(1).codec(Codec.RAW_VIDEO).timeBase(new Rational(1, 25)).width(16)
                .height(8).frameRate(new Rational(25, 1)).codecConfig(format.toCodecConfig()).build();
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(track);
            for (var frame = 0; frame < 3; frame++) {
                var data = new byte[(int) format.frameSize(16, 8)];
                Arrays.fill(data, 0, 16 * 8, (byte) (40 + 80 * frame));
                Arrays.fill(data, 16 * 8, data.length, (byte) 128);
                muxer.writePacket(new Packet(1, data, frame, frame, 1, true));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static void assertSameThumbnail(Thumbnail expected, Thumbnail actual) {
        assertEquals(expected.timestampMicros(), actual.timestampMicros());
        assertEquals(expected.picture().width(), actual.picture().width());
        assertEquals(expected.picture().height(), actual.picture().height());
        assertArrayEquals(expected.picture().pixels(), actual.picture().pixels());
    }

    @Test
    @DisplayName("loudness, silence and ReplayGain of byte[] equal those of a MediaSource")
    void loudness() throws Exception {
        var data = PreviewApiTest.wav();
        var copy = data.clone();
        MediaSource source = MediaSource.of(data);
        assertEquals(Loudness.measure(source), measureInMemory(data));
        assertEquals(Loudness.measure(source, LoudnessMeterOptions.defaults()),
                measureInMemory(data, LoudnessMeterOptions.defaults()));
        assertEquals(Loudness.normalizationGainDb(source, LoudnessNormalization.ebuR128()),
                gainInMemory(data, LoudnessNormalization.ebuR128()));
        assertEquals(Loudness.detectSilence(source), silenceInMemory(data));
        assertEquals(Loudness.detectSilence(source, SilenceDetectorOptions.defaults()),
                silenceInMemory(data, SilenceDetectorOptions.defaults()));
        assertEquals(new ReplayGainScanner().addTrack(source), replayGainInMemory(new ReplayGainScanner(), data));
        assertArrayEquals(copy, data, "the input is not modified");
    }

    @Test
    @DisplayName("Waveform.measure(byte[]) equals Waveform.measure(MediaSource)")
    void waveform() throws Exception {
        var data = PreviewApiTest.wav();
        MediaSource source = MediaSource.of(data);
        PreviewApiTest.assertSameWaveform(Waveform.measure(source), waveformInMemory(data));
        var options = WaveformOptions.builder().buckets(17).build();
        PreviewApiTest.assertSameWaveform(Waveform.measure(source, options), waveformInMemory(data, options));
    }

    @Test
    @DisplayName("Thumbnails.at(byte[]) and evenly(byte[]) equal the MediaSource methods")
    void thumbnails() throws Exception {
        var data = rawVideo();
        MediaSource source = MediaSource.of(data);
        assertSameThumbnail(Thumbnails.at(source, 40_000), thumbnailInMemory(data, 40_000));
        var full = ThumbnailOptions.fullSize();
        assertSameThumbnail(Thumbnails.at(source, 80_000, full), thumbnailInMemory(data, 80_000, full));
        var expected = Thumbnails.evenly(source, 2);
        var actual = evenlyInMemory(data, 2);
        assertEquals(expected.size(), actual.size());
        for (var index = 0; index < expected.size(); index++) {
            assertSameThumbnail(expected.get(index), actual.get(index));
        }
        assertEquals(Thumbnails.evenly(source, 3, full).size(), evenlyInMemory(data, 3, full).size());
        assertThrows(IllegalArgumentException.class, () -> evenlyInMemory(data, 0));
    }

    @Test
    @DisplayName("Subtitles.read(byte[]) equals Subtitles.read(MediaSource); a file without a bitmap track is Unsupported")
    void subtitles() throws Exception {
        MediaSource source = MediaSource.of(SUBRIP);
        var cues = cuesInMemory(SUBRIP);
        assertEquals(2, cues.size());
        assertEquals(Subtitles.read(source), cues);
        assertEquals(Subtitles.read(source, SubtitleReaderOptions.defaults()),
                cuesInMemory(SUBRIP, SubtitleReaderOptions.defaults()));
        assertThrows(MediaException.Unsupported.class, () -> bitmapsInMemory(SUBRIP));
        assertThrows(MediaException.Unsupported.class,
                () -> bitmapsInMemory(SUBRIP, SubtitleReaderOptions.defaults()));
    }

    @Test
    @DisplayName("isFastStart(byte[]) equals isFastStart(MediaSource)")
    void fastStart() throws Exception {
        var data = PreviewApiTest.wav();
        assertFalse(fastStartInMemory(data));
        for (var fast : new boolean[]{true, false}) {
            var sink = MediaSink.memory();
            var input = PreviewApiTest.wav();
            try (var muxer = new Mp4Muxer(sink, Mp4MuxerOptions.mp4().toBuilder().fastStart(fast).build())) {
                try (var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(MediaSource.of(input))) {
                    muxer.addTrack(demuxer.tracks().getFirst());
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        muxer.writePacket(packet);
                    }
                }
                muxer.finish();
            }
            var mp4 = sink.toByteArray();
            assertEquals(Mp4Remuxer.isFastStart(MediaSource.of(mp4)), fastStartInMemory(mp4));
            assertEquals(fast, fastStartInMemory(mp4));
            assertFalse(fastStartInMemory(Arrays.copyOf(mp4, 20)), "cut short");
        }
    }

    @Test
    @DisplayName("an input cut short fails as Malformed, and an HLS playlist is refused")
    void refusals() throws Exception {
        var data = PreviewApiTest.wav();
        var cut = Arrays.copyOf(data, 30);
        assertThrows(MediaException.Malformed.class, () -> measureInMemory(cut));
        assertThrows(MediaException.Malformed.class, () -> waveformInMemory(cut));
        assertThrows(MediaException.Malformed.class, () -> silenceInMemory(cut));
        var video = rawVideo();
        assertThrows(MediaException.Malformed.class, () -> thumbnailInMemory(Arrays.copyOf(video, 40), 0));
        for (var refused : List.<Refusal>of(InMemoryFacadesTest::measureInMemory, InMemoryFacadesTest::silenceInMemory,
                InMemoryFacadesTest::waveformInMemory, InMemoryFacadesTest::cuesInMemory,
                InMemoryFacadesTest::bitmapsInMemory, bytes -> thumbnailInMemory(bytes, 0),
                bytes -> evenlyInMemory(bytes, 2), bytes -> replayGainInMemory(new ReplayGainScanner(), bytes))) {
            var failure = assertThrows(MediaException.Unsupported.class, () -> refused.call(PLAYLIST));
            assertTrue(failure.getMessage().contains("many files"), failure.getMessage());
        }
    }

    /**
     * An in-memory call of one of the entry points.
     */
    private interface Refusal {
        Object call(byte[] data) throws MediaException, InterruptedException;
    }
}

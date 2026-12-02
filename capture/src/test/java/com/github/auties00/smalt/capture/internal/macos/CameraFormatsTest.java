package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.CameraPixelFormat;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers mode listing and mode selection on format lists shaped like the ones real cameras
 * report: a built-in camera with continuous 1-30 fps ranges, a webcam with discrete rates, and
 * NTSC-style 29.97 fps formats.
 */
@DisplayName("camera formats")
class CameraFormatsTest {
    private static final int NV12 = FourCc.NV12_VIDEO_RANGE;
    private static final int YUY2 = FourCc.of("yuvs");

    private static CameraFormats.RateRange range(long minValue, int minScale, long maxValue, int maxScale) {
        var minDuration = CmTime.of(minValue, minScale);
        var maxDuration = CmTime.of(maxValue, maxScale);
        return new CameraFormats.RateRange((double) maxScale / maxValue, (double) minScale / minValue, minDuration, maxDuration);
    }

    private static CameraFormats.RateRange fixed(int fps) {
        return range(1, fps, 1, fps);
    }

    private static CameraFormats.Format format(int width, int height, int pixelFormat, CameraFormats.RateRange... ranges) {
        return new CameraFormats.Format(width, height, pixelFormat, List.of(ranges));
    }

    private static final List<CameraFormats.Format> BUILT_IN = List.of(
            format(640, 480, NV12, range(1, 30, 1, 1)),
            format(1280, 720, NV12, range(1, 30, 1, 1)),
            format(1920, 1080, NV12, range(1, 30, 1, 1)),
            format(1920, 1080, YUY2, range(1, 30, 1, 1)));

    private static final List<CameraFormats.Format> WEBCAM = List.of(
            format(1280, 720, YUY2, fixed(10), fixed(5)),
            format(640, 480, YUY2, fixed(30), fixed(15)),
            format(1280, 720, NV12, fixed(30)),
            format(0, 0, 0),
            format(320, 240, YUY2, range(1001, 30000, 1001, 30000)));

    @Nested
    @DisplayName("listing")
    class Listing {
        @Test
        @DisplayName("lists one mode per format and range, largest first then fastest first, without duplicates")
        void order() {
            var modes = CameraFormats.modes(WEBCAM);
            assertEquals(List.of(
                    CaptureMode.of(1280, 720, 30, CameraPixelFormat.YUV420),
                    CaptureMode.of(1280, 720, 10, CameraPixelFormat.YUV422),
                    CaptureMode.of(1280, 720, 5, CameraPixelFormat.YUV422),
                    CaptureMode.of(640, 480, 30, CameraPixelFormat.YUV422),
                    CaptureMode.of(640, 480, 15, CameraPixelFormat.YUV422),
                    new CaptureMode(320, 240, new Rational(30000, 1001), CameraPixelFormat.YUV422)), modes);
        }

        @Test
        @DisplayName("lists a size offered in two pixel format families once per family, and a repeated one once")
        void deduplicates() {
            var modes = CameraFormats.modes(BUILT_IN);
            assertEquals(List.of(CaptureMode.of(1920, 1080, 30, CameraPixelFormat.YUV420),
                    CaptureMode.of(1920, 1080, 30, CameraPixelFormat.YUV422),
                    CaptureMode.of(1280, 720, 30, CameraPixelFormat.YUV420),
                    CaptureMode.of(640, 480, 30, CameraPixelFormat.YUV420)), modes);
            var twice = List.of(format(640, 480, NV12, fixed(30)), format(640, 480, FourCc.NV12_FULL_RANGE, fixed(30)));
            assertEquals(List.of(CaptureMode.of(640, 480, 30, CameraPixelFormat.YUV420)), CameraFormats.modes(twice));
        }

        @Test
        @DisplayName("names the family of each media subtype, compressed ones included, and none for others")
        void families() {
            var formats = List.of(format(1920, 1080, FourCc.H264, fixed(30)), format(1920, 1080, FourCc.of("dmb1"), fixed(30)),
                    format(1920, 1080, FourCc.of("x420"), fixed(30)), format(1920, 1080, FourCc.of("v308"), fixed(30)));
            assertEquals(List.of(CaptureMode.of(1920, 1080, 30, CameraPixelFormat.YUV420_HIGH_DEPTH),
                    CaptureMode.of(1920, 1080, 30, CameraPixelFormat.MJPEG),
                    CaptureMode.of(1920, 1080, 30, CameraPixelFormat.H264),
                    CaptureMode.of(1920, 1080, 30)), CameraFormats.modes(formats));
            assertEquals(CameraPixelFormat.HEVC, FourCc.family(FourCc.HEVC));
            assertEquals(CameraPixelFormat.HEVC, FourCc.family(FourCc.HEVC_IN_BAND));
            assertEquals(CameraPixelFormat.GRAY, FourCc.family(FourCc.of("L008")));
            assertEquals(CameraPixelFormat.GRAY_HIGH_DEPTH, FourCc.family(FourCc.of("L016")));
            assertEquals(CameraPixelFormat.RGB, FourCc.family(FourCc.BGRA));
            assertEquals(CameraPixelFormat.YUV422, FourCc.family(FourCc.of("2vuy")));
        }

        @Test
        @DisplayName("derives the rate from maxFrameRate when the duration is not numeric")
        void fallbackRate() {
            var broken = new CameraFormats.RateRange(1, 29.97, new CmTime(0, 0, 0, 0), new CmTime(0, 0, 0, 0));
            var modes = CameraFormats.modes(List.of(format(640, 480, NV12, broken)));
            assertEquals(List.of(new CaptureMode(640, 480, new Rational(2997, 100), CameraPixelFormat.YUV420)), modes);
        }

        @Test
        @DisplayName("skips ranges without any rate")
        void skipsEmptyRates() {
            var empty = new CameraFormats.RateRange(Double.NaN, 0, new CmTime(0, 0, 0, 0), new CmTime(0, 0, 0, 0));
            assertTrue(CameraFormats.modes(List.of(format(640, 480, NV12, empty))).isEmpty());
        }
    }

    @Nested
    @DisplayName("selection")
    class Selection {
        @Test
        @DisplayName("picks the NV12 format among equal sizes and the exact frame duration inside a range")
        void insideRange() {
            var selection = CameraFormats.select(BUILT_IN, CaptureMode.of(1920, 1080, 15)).orElseThrow();
            assertEquals(2, selection.index());
            assertEquals(CmTime.of(1, 15), selection.frameDuration());
            assertEquals(CaptureMode.of(1920, 1080, 15, CameraPixelFormat.YUV420), selection.mode());
        }

        @Test
        @DisplayName("a mode's family picks that format, and without one a pass-through format is never picked")
        void family() {
            var formats = List.of(format(1920, 1080, FourCc.H264, fixed(30)), format(1920, 1080, FourCc.of("dmb1"), fixed(30)),
                    format(1920, 1080, YUY2, fixed(30)));
            assertEquals(2, CameraFormats.select(formats, CaptureMode.of(1920, 1080, 30)).orElseThrow().index());
            assertEquals(1, CameraFormats.select(formats, CaptureMode.of(1920, 1080, 30, CameraPixelFormat.MJPEG))
                    .orElseThrow().index());
            var h264 = CameraFormats.select(formats, CaptureMode.of(1920, 1080, 30, CameraPixelFormat.H264)).orElseThrow();
            assertEquals(0, h264.index());
            assertEquals(CameraPixelFormat.H264, h264.mode().format());
            assertTrue(CameraFormats.select(formats, CaptureMode.of(1920, 1080, 30, CameraPixelFormat.HEVC)).isEmpty());
            assertTrue(CameraFormats.select(formats.subList(0, 1), CaptureMode.of(1920, 1080, 30)).isEmpty());
        }

        @Test
        @DisplayName("prefers an NV12 format listed after a non-NV12 one")
        void prefersNv12() {
            var formats = List.of(format(1280, 720, YUY2, fixed(30)), format(1280, 720, NV12, fixed(30)));
            assertEquals(1, CameraFormats.select(formats, CaptureMode.of(1280, 720, 30)).orElseThrow().index());
        }

        @Test
        @DisplayName("returns the range's own duration object when the request equals a limit")
        void exactLimit() {
            var selection = CameraFormats.select(WEBCAM, CaptureMode.of(640, 480, 15)).orElseThrow();
            assertEquals(1, selection.index());
            assertEquals(CmTime.of(1, 15), selection.frameDuration());
        }

        @Test
        @DisplayName("snaps 30 fps to a 29.97 fps format")
        void snapsNtsc() {
            var selection = CameraFormats.select(WEBCAM, CaptureMode.of(320, 240, 30)).orElseThrow();
            assertEquals(4, selection.index());
            assertEquals(CmTime.of(1001, 30000), selection.frameDuration());
            assertEquals(new Rational(30000, 1001), selection.mode().frameRate());
        }

        @Test
        @DisplayName("rejects sizes and rates no format offers")
        void rejects() {
            assertTrue(CameraFormats.select(WEBCAM, CaptureMode.of(1280, 720, 60)).isEmpty());
            assertTrue(CameraFormats.select(WEBCAM, CaptureMode.of(1280, 720, 20)).isEmpty());
            assertTrue(CameraFormats.select(WEBCAM, CaptureMode.of(800, 600, 30)).isEmpty());
            assertTrue(CameraFormats.select(BUILT_IN, CaptureMode.of(640, 480, 31)).isEmpty());
        }

        @Test
        @DisplayName("ignores ranges whose durations are not numeric or inverted")
        void brokenRanges() {
            var inverted = range(1, 1, 1, 30);
            var invalid = new CameraFormats.RateRange(1, 30, new CmTime(1, 30, 0, 0), CmTime.of(1, 1));
            var formats = List.of(format(640, 480, NV12, inverted, invalid));
            assertTrue(CameraFormats.select(formats, CaptureMode.of(640, 480, 15)).isEmpty());
        }
    }

    @Nested
    @DisplayName("active format")
    class Active {
        @Test
        @DisplayName("keeps the active duration when the active format admits it")
        void keepsDuration() {
            var selection = CameraFormats.active(BUILT_IN, 1, CmTime.of(1, 24)).orElseThrow();
            assertEquals(1, selection.index());
            assertEquals(CaptureMode.of(1280, 720, 24), selection.mode());
        }

        @Test
        @DisplayName("falls back to the fastest rate of the active format")
        void fallsBack() {
            var selection = CameraFormats.active(WEBCAM, 0, new CmTime(0, 0, 0, 0)).orElseThrow();
            assertEquals(CmTime.of(1, 10), selection.frameDuration());
        }

        @Test
        @DisplayName("finds nothing for an unknown or empty active format")
        void nothing() {
            assertTrue(CameraFormats.active(WEBCAM, -1, CmTime.of(1, 30)).isEmpty());
            assertTrue(CameraFormats.active(WEBCAM, 3, CmTime.of(1, 30)).isEmpty());
            assertTrue(CameraFormats.active(WEBCAM, 99, CmTime.of(1, 30)).isEmpty());
        }
    }
}

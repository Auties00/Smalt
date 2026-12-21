package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.internal.macos.MacVirtualCameras.SinkFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static java.lang.foreign.MemoryLayout.PathElement.groupElement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Checks how the format of a camera extension's sink stream is chosen, and the layout of the timing a sample
 * buffer carries ({@code CMSampleTimingInfo}, three {@code CMTime}s in {@code CMSampleBuffer.h}).
 */
@DisplayName("macOS virtual camera formats")
class VirtualCameraFormatsTest {
    private static final SinkFormat BGRA_720 = new SinkFormat(1280, 720, FourCc.BGRA);
    private static final SinkFormat UYVY_720 = new SinkFormat(1280, 720, FourCc.UYVY);
    private static final SinkFormat NV12_720 = new SinkFormat(1280, 720, FourCc.NV12_VIDEO_RANGE);
    private static final SinkFormat NV12_1080 = new SinkFormat(1920, 1080, FourCc.NV12_VIDEO_RANGE);

    @Test
    @DisplayName("the current format is kept when it has the size and a filled pixel format")
    void keepsCurrent() {
        assertEquals(UYVY_720, SinkFormat.choose(List.of(NV12_720, UYVY_720), UYVY_720, 1280, 720));
        assertEquals(UYVY_720, SinkFormat.choose(List.of(BGRA_720, UYVY_720), BGRA_720, 1280, 720),
                "a current BGRA format gives way to a Y'CbCr one");
    }

    @Test
    @DisplayName("otherwise the offered format of the size that comes first in the preference order")
    void prefersSemiPlanarOverPacked() {
        assertEquals(NV12_720, SinkFormat.choose(List.of(BGRA_720, UYVY_720, NV12_720, NV12_1080), NV12_1080,
                1280, 720));
        assertEquals(new SinkFormat(640, 480, FourCc.PLANAR_420), SinkFormat.choose(List.of(
                new SinkFormat(640, 480, FourCc.YUYV), new SinkFormat(640, 480, FourCc.PLANAR_420)), null, 640, 480));
    }

    @Test
    @DisplayName("a sink with only BGRA is filled in BGRA; one with only another size offers nothing to fill")
    void nothingFits() {
        assertEquals(BGRA_720, SinkFormat.choose(List.of(BGRA_720, NV12_1080), BGRA_720, 1280, 720));
        assertEquals(BGRA_720, SinkFormat.choose(List.of(NV12_1080, BGRA_720), null, 1280, 720));
        assertNull(SinkFormat.choose(List.of(NV12_1080), null, 1280, 720));
        assertNull(SinkFormat.choose(List.of(), null, 1280, 720));
    }

    @Test
    @DisplayName("formats print as size and four-character code")
    void describes() {
        assertEquals("1280x720 '2vuy'", UYVY_720.toString());
    }

    @Test
    @DisplayName("CMSampleTimingInfo is duration, presentation and decode time, 24 bytes each")
    void timingLayout() {
        assertEquals(72, CmTime.SAMPLE_TIMING.byteSize());
        assertEquals(24, CmTime.SAMPLE_TIMING.byteOffset(
                groupElement("presentationTimeStamp")));
        assertEquals(48, CmTime.SAMPLE_TIMING.byteOffset(
                groupElement("decodeTimeStamp")));
    }
}

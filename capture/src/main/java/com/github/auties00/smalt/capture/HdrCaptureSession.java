package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;

import java.util.Optional;

/**
 * Delivers the frames of a screen in high dynamic range: 10-bit 4:2:0 pictures in the PQ format of ITU-R
 * BT.2100 (HDR10), the format HDR video encoders take.
 *
 * <p>A session is opened with {@link VideoDevices#openHdrCapture(CaptureDevice.Screen, ScreenCaptureOptions)}
 * and behaves like a {@link VideoCaptureSession}: {@link #read()} blocks until the next frame and returns
 * {@code null} at the end, a slow reader receives the newest frame, the picture belongs to the session and
 * stays valid until the next read or {@link #close()}, and timestamps are on a monotonic microsecond clock
 * that starts near zero when the session opens. Every picture is a {@link Yuv16Picture} of
 * {@value #BIT_DEPTH}-bit samples in the color of {@link #COLOR}: BT.2020 primaries and matrix, the SMPTE
 * ST 2084 perceptual quantizer, limited range (luma 64 to 940, chroma 64 to 960). Chroma is the average
 * of the R'G'B' of the 2x2 pixels it covers.
 *
 * <p>The luminance of the pictures is the absolute luminance the display shows, so a desktop in HDR mode
 * keeps its highlights, and standard-dynamic-range content stays at the level the system gives it. The
 * systems capture as follows:
 * <ul>
 *   <li>Windows: desktop duplication in 16-bit floating point ({@code IDXGIOutput5::DuplicateOutput1},
 *       Windows 10 1703 and later), whose linear scRGB value 1.0 is 80 cd/m2, converted from BT.709 to
 *       BT.2020 primaries with the matrix of ITU-R BT.2087; the pointer is drawn at the SDR white level
 *       the user set for the display. Where the system delivers 8-bit sRGB instead (duplication before
 *       Windows 10 1703, or the GDI copy that replaces a refused duplication), the pixels are decoded with
 *       the sRGB transfer and white is 80 cd/m2, as the system maps SDR content to scRGB itself.</li>
 *   <li>macOS: a ScreenCaptureKit stream in the HDR range of the display (macOS 15 and later), in 10-bit
 *       BT.2100 PQ as the system renders it.</li>
 *   <li>Linux: not available (neither X11 nor the screen cast portal deliver HDR); opening throws
 *       {@link CaptureException.Unsupported}.</li>
 * </ul>
 *
 * <p>A session is read by one thread at a time; {@link #close()} may be called from any thread, also while
 * another thread is blocked in {@link #read()}, and the other methods are safe from any thread.
 */
public interface HdrCaptureSession extends AutoCloseable {
    /**
     * The bit depth of the delivered samples.
     */
    int BIT_DEPTH = 10;

    /**
     * The color of the delivered pictures: BT.2020 matrix and primaries, PQ transfer, limited range.
     */
    ColorInfo COLOR = new ColorInfo(MatrixCoefficients.BT2020_NCL, ColorRange.LIMITED, ColorPrimaries.BT2020,
            TransferCharacteristics.PQ);

    /**
     * Returns the screen this session captures.
     *
     * @return the screen
     */
    CaptureDevice.Screen device();

    /**
     * Returns the width of the delivered pictures.
     *
     * @return the width in pixels, even
     */
    int width();

    /**
     * Returns the height of the delivered pictures.
     *
     * @return the height in pixels, even
     */
    int height();

    /**
     * Returns the next frame, blocking until the screen produces it.
     *
     * @return the frame, valid until the next call, or {@code null} once the session is closed or the
     * screen is gone
     * @throws CaptureException if the capture fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    Frame read() throws CaptureException, InterruptedException;

    /**
     * Returns the sound captured with the picture, when the options asked for it; see
     * {@link VideoCaptureSession#audio()}.
     *
     * @return the audio session, or empty when the sound is not captured
     */
    Optional<AudioCaptureSession> audio();

    /**
     * Stops capturing, closes the {@linkplain #audio() audio session} and releases the screen; a
     * {@link #read()} blocked in another thread returns {@code null}. Closing a closed session does nothing.
     */
    @Override
    void close();

    /**
     * Pairs a captured picture with its capture time.
     *
     * <p>The record is immutable, but its picture belongs to the session, which may overwrite it after the
     * next {@link HdrCaptureSession#read()} or {@link HdrCaptureSession#close()}.
     *
     * @param picture the {@value HdrCaptureSession#BIT_DEPTH}-bit 4:2:0 picture
     * @param timestampMicros the capture time on the session's monotonic clock, in microseconds
     */
    record Frame(Yuv16Picture picture, long timestampMicros) {
    }
}

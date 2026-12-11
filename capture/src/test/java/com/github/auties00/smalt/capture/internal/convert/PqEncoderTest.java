package com.github.auties00.smalt.capture.internal.convert;

import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the BT.2100 PQ encoding of linear scRGB light against zimg, through FFmpeg's {@code zscale} filter.
 *
 * <p>The oracle converts the same linear BT.709 pixels, read as scRGB (1.0 at {@code npl=80} cd/m²), to
 * BT.2020 primaries and the SMPTE ST 2084 transfer in single-precision floating point, without zimg's
 * approximate transfer ({@code agamma=false}), and returns the R'G'B' signal. The expected samples follow
 * from that signal by the equations of ITU-R BT.2100: the signal clamped to its domain 0..1 (zimg leaves the
 * signal of light above 10000 cd/m² above 1 and maps negative light to 0), {@code Y' = 0.2627 R' +
 * 0.6780 G' + 0.0593 B'}, the color differences of the 2x2 average R'G'B' for 4:2:0 chroma, and narrow-range
 * 10-bit quantization rounded to nearest. A sample may differ by one code value where the exact value lies
 * within the single-precision error of a rounding boundary, which a few samples in a thousand do.
 */
@DisplayName("BT.2100 PQ encoding of scRGB")
class PqEncoderTest {
    private static final int WIDTH = 64;

    private static final int HEIGHT = 32;

    /** Returns linear scRGB light spanning black, the SDR range, HDR highlights, clipped peaks and negative light. */
    private static float[] light() {
        var random = new SplittableRandom(2100);
        var pixels = new float[3 * WIDTH * HEIGHT];
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = switch (random.nextInt(8)) {
                case 0 -> 0;
                case 1 -> (float) Math.pow(10, -9 + 6 * random.nextDouble());
                case 2 -> (float) -random.nextDouble(0.2);
                case 3 -> (float) (125 + random.nextDouble(200));
                default -> (float) Math.pow(10, -3 + 5 * random.nextDouble());
            };
        }
        return pixels;
    }

    /** Converts the light with zimg to PQ BT.2020 R'G'B', returned as interleaved floats. */
    private static float[] oracle(float[] light) throws IOException {
        var planes = ByteBuffer.allocate(4 * light.length).order(ByteOrder.LITTLE_ENDIAN);
        // gbrpf32 holds the green, blue and red planes in that order
        for (var channel : new int[]{1, 2, 0}) {
            for (var pixel = 0; pixel < WIDTH * HEIGHT; pixel++) {
                planes.putFloat(light[3 * pixel + channel]);
            }
        }
        var output = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), planes.array(), List.of("-v", "error",
                "-f", "rawvideo", "-pix_fmt", "gbrpf32le", "-s", WIDTH + "x" + HEIGHT, "-i", "-", "-vf",
                "zscale=tin=linear:pin=709:min=gbr:rin=full:npl=80:agamma=false:t=smpte2084:p=2020:m=gbr:r=full,"
                + "format=gbrpf32le", "-f", "rawvideo", "-"));
        assertEquals(4 * light.length, output.length, "one float per sample");
        var read = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN);
        var signal = new float[light.length];
        for (var channel : new int[]{1, 2, 0}) {
            for (var pixel = 0; pixel < WIDTH * HEIGHT; pixel++) {
                signal[3 * pixel + channel] = Math.clamp(read.getFloat(), 0f, 1f);
            }
        }
        return signal;
    }

    @Test
    @DisplayName("encodes luma and 4:2:0 chroma as zimg's PQ signal quantized by BT.2100")
    void matchesZimg() throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        Oracle.assumeFilter("zscale");
        var light = light();
        var signal = oracle(light);
        var picture = Yuv16Picture.allocate(WIDTH, HEIGHT, ChromaFormat.YUV420, 10, false, HdrCaptureSession.COLOR);
        var encoder = new PqEncoder();
        var row = 3 * WIDTH;
        for (var y = 0; y < HEIGHT; y += 2) {
            var upper = new float[row];
            var lower = new float[row];
            System.arraycopy(light, y * row, upper, 0, row);
            System.arraycopy(light, (y + 1) * row, lower, 0, row);
            encoder.encode(upper, lower, 0, WIDTH, picture, y);
        }
        var samples = 0;
        var exact = 0;
        var worst = 0;
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                var p = 3 * (y * WIDTH + x);
                var expected = (int) Math.round(64 + 876 * (0.2627 * signal[p] + 0.6780 * signal[p + 1] + 0.0593 * signal[p + 2]));
                var difference = Math.abs(expected - picture.y()[y * picture.yStride() + x]);
                worst = Math.max(worst, difference);
                exact += difference == 0 ? 1 : 0;
                samples++;
            }
        }
        for (var y = 0; y < HEIGHT; y += 2) {
            for (var x = 0; x < WIDTH; x += 2) {
                var r = 0.0;
                var g = 0.0;
                var b = 0.0;
                for (var dy = 0; dy < 2; dy++) {
                    for (var dx = 0; dx < 2; dx++) {
                        var p = 3 * ((y + dy) * WIDTH + x + dx);
                        r += signal[p] / 4.0;
                        g += signal[p + 1] / 4.0;
                        b += signal[p + 2] / 4.0;
                    }
                }
                var luma = 0.2627 * r + 0.6780 * g + 0.0593 * b;
                var cb = (int) Math.round(512 + 896 * (b - luma) / 1.8814);
                var cr = (int) Math.round(512 + 896 * (r - luma) / 1.4746);
                var index = (y / 2) * picture.uvStride() + x / 2;
                var du = Math.abs(cb - picture.u()[index]);
                var dv = Math.abs(cr - picture.v()[index]);
                worst = Math.max(worst, Math.max(du, dv));
                exact += (du == 0 ? 1 : 0) + (dv == 0 ? 1 : 0);
                samples += 2;
            }
        }
        System.out.println("PQ encoding against zimg: " + exact + " of " + samples + " samples exact, worst " + worst);
        assertTrue(worst <= 1, "a sample is " + worst + " code values off");
        assertTrue(exact >= samples * 0.99, exact + " of " + samples + " samples exact");
    }

    @Test
    @DisplayName("black is code 64, SDR white (80 cd/m²) and the 10000 cd/m² peak land on their BT.2100 code values")
    void anchors() {
        var picture = Yuv16Picture.allocate(2, 2, ChromaFormat.YUV420, 10, false, HdrCaptureSession.COLOR);
        var encoder = new PqEncoder();
        encoder.encode(new float[]{0, 0, 0, 1, 1, 1}, new float[]{125, 125, 125, 200, 200, 200}, 0, 2, picture, 0);
        assertEquals(64, picture.y()[0], "black");
        // PQ of 80 cd/m^2 is 0.4858571, 64 + 876 * 0.4858571 = 489.6
        assertEquals(490, picture.y()[1], "scRGB white, 80 cd/m^2");
        assertEquals(940, picture.y()[picture.yStride()], "10000 cd/m^2, the PQ peak");
        assertEquals(940, picture.y()[picture.yStride() + 1], "above the peak, clipped");
        assertEquals(512, picture.u()[0], "neutral gray has no color difference");
        assertEquals(512, picture.v()[0], "neutral gray has no color difference");
    }
}

package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Tolerance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers high-bit-depth animations: the frames of libavif's 12-bit image sequence read as 16-bit RGBA images, which
 * match libavif's own 16-bit decode of each frame ({@code avifdec --index --depth 16}), and still read into the
 * 8-bit types the reader offers after them.
 */
@DisplayName("ImageIO high-bit-depth animation frames")
class ImageIoDeepAnimationTest {
    private static final String VECTOR = "libavif-colors-animated-12bpc-keyframes-0-2-3.avif";

    private static final Duration TIMEOUT = Duration.ofMinutes(1);

    /** {@return frame {@code index} as libavif decodes it, as 16-bit RGBA samples} */
    private static short[] libavif(Path file, int index, Path directory) throws IOException {
        var png = directory.resolve("frame-" + index + ".png");
        var raw = directory.resolve("frame-" + index + ".rgba64");
        Oracle.run(Oracle.Tool.AVIFDEC, TIMEOUT, List.of("--index", Integer.toString(index), "--depth", "16",
                file.toString(), png.toString()));
        Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, List.of("-v", "error", "-y", "-i", png.toString(), "-f", "rawvideo",
                "-pix_fmt", "rgba64le", raw.toString()));
        var bytes = ByteBuffer.wrap(Files.readAllBytes(raw)).order(ByteOrder.LITTLE_ENDIAN);
        var samples = new short[bytes.remaining() / 2];
        bytes.asShortBuffer().get(samples);
        return samples;
    }

    @ParameterizedTest(name = "frame {0}")
    @ValueSource(ints = {0, 1, 3})
    @DisplayName("frames read as 16-bit RGBA images matching libavif's 16-bit decode")
    void deepFrames(int index, @TempDir Path directory) throws IOException {
        var file = Conformance.vector(VECTOR);
        var reader = ImageIO.getImageReadersByFormatName("avif").next();
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            reader.setInput(input);
            var first = reader.getImageTypes(index).next();
            assertEquals(DataBuffer.TYPE_USHORT, first.getSampleModel().getDataType());
            assertEquals(4, first.getNumBands());
            var image = reader.read(index);
            assertEquals(DataBuffer.TYPE_USHORT, image.getRaster().getDataBuffer().getDataType());
            var raster = image.getRaster();
            var actual = new short[image.getWidth() * image.getHeight() * 4];
            var pixel = new int[4];
            for (var y = 0; y < image.getHeight(); y++) {
                for (var x = 0; x < image.getWidth(); x++) {
                    raster.getPixel(x, y, pixel);
                    for (var c = 0; c < 4; c++) {
                        actual[(y * image.getWidth() + x) * 4 + c] = (short) pixel[c];
                    }
                }
            }
            // an 8-bit destination type still reads the frame, reduced
            var param = reader.getDefaultReadParam();
            param.setDestinationType(ImageTypeSpecifier.createFromBufferedImageType(BufferedImage.TYPE_INT_ARGB));
            var eightBit = reader.read(index, param);
            assertEquals(BufferedImage.TYPE_INT_ARGB, eightBit.getType());
            assertEquals((pixel[0] * 255 + 32767) / 65535, eightBit.getRGB(image.getWidth() - 1, image.getHeight() - 1) >> 16 & 0xFF, 1);

            Oracle.assume(Oracle.Tool.AVIFDEC);
            Oracle.assume(Oracle.Tool.FFMPEG);
            var expected = libavif(file, index, directory);
            assertEquals(expected.length, actual.length);
            // the YCbCr to RGB conversions of the two decoders round differently
            Tolerance.psnr(50).assertWithin("frame " + index, expected, actual, 16);
        } finally {
            reader.dispose();
        }
    }
}

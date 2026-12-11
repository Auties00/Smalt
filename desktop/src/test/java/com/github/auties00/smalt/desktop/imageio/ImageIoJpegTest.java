package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the {@code smalt-jpeg} reader: the JPEG processes the JDK's reader cannot decode (lossless, arithmetic
 * coding, 12 and 16-bit samples) read through {@link ImageIO#read} against libjpeg-turbo's {@code cjpeg} and
 * {@code djpeg}, while baseline files stay with the JDK.
 */
@DisplayName("ImageIO smalt-jpeg reader")
class ImageIoJpegTest {
    private static final Duration TIMEOUT = Duration.ofMinutes(1);

    private static final int WIDTH = 37;

    private static final int HEIGHT = 23;

    /** {@return a deterministic test pattern of {@code count} samples in {@code [0, maxval]}} */
    private static int[] pattern(int count, int maxval, int seed) {
        var samples = new int[count];
        var state = seed * 2654435761L;
        for (var i = 0; i < count; i++) {
            state = state * 6364136223846793005L + 1442695040888963407L;
            var x = i % WIDTH;
            // a smooth ramp with noise, so that the coders see both runs and detail
            var ramp = (long) x * maxval / WIDTH;
            var noise = (state >>> 33) % (maxval / 8 + 1);
            samples[i] = (int) Math.min(maxval, (ramp + noise) % (maxval + 1));
        }
        return samples;
    }

    /** {@return a binary PGM (one component) or PPM (three components) holding {@code samples}} */
    private static byte[] pnm(int components, int maxval, int[] samples) {
        var bytes = new ByteArrayOutputStream();
        bytes.writeBytes(((components == 1 ? "P5" : "P6") + "\n" + WIDTH + " " + HEIGHT + "\n" + maxval + "\n")
                .getBytes(StandardCharsets.US_ASCII));
        for (var sample : samples) {
            if (maxval > 255) {
                bytes.write(sample >>> 8);
            }
            bytes.write(sample);
        }
        return bytes.toByteArray();
    }

    /** {@return the samples of a binary PGM or PPM, after its header} */
    private static int[] samples(byte[] pnm) {
        var at = 0;
        var fields = new ArrayList<String>();
        while (fields.size() < 4) {
            while (Character.isWhitespace(pnm[at])) {
                at++;
            }
            if (pnm[at] == '#') {
                while (pnm[at] != '\n') {
                    at++;
                }
                continue;
            }
            var start = at;
            while (!Character.isWhitespace(pnm[at])) {
                at++;
            }
            fields.add(new String(pnm, start, at - start, StandardCharsets.US_ASCII));
        }
        at++;
        var components = fields.getFirst().equals("P5") ? 1 : 3;
        var count = Integer.parseInt(fields.get(1)) * Integer.parseInt(fields.get(2)) * components;
        var wide = Integer.parseInt(fields.get(3)) > 255;
        var result = new int[count];
        for (var i = 0; i < count; i++) {
            result[i] = wide ? (pnm[at + 2 * i] & 0xFF) << 8 | pnm[at + 2 * i + 1] & 0xFF : pnm[at + i] & 0xFF;
        }
        return result;
    }

    /** Codes a PNM with {@code cjpeg} and the given options. */
    private static byte[] cjpeg(byte[] pnm, String... options) throws IOException {
        Oracle.assume(Oracle.Tool.CJPEG);
        return Oracle.run(Oracle.Tool.CJPEG, TIMEOUT, pnm, List.of(options));
    }

    /** {@return the PNM {@code djpeg -dct int} decodes a JPEG file to} */
    private static int[] djpeg(byte[] jpeg, Path directory) throws IOException {
        Oracle.assume(Oracle.Tool.DJPEG);
        var input = directory.resolve("djpeg-input.jpg");
        Files.write(input, jpeg);
        return samples(Oracle.run(Oracle.Tool.DJPEG, TIMEOUT, List.of("-dct", "int", "-pnm", input.toString())));
    }

    /** {@return the samples of a read image: gray, or red, green and blue interleaved} */
    private static int[] samples(BufferedImage image, int components) {
        var raster = image.getRaster();
        var result = new int[image.getWidth() * image.getHeight() * components];
        for (var y = 0; y < image.getHeight(); y++) {
            for (var x = 0; x < image.getWidth(); x++) {
                for (var c = 0; c < components; c++) {
                    result[(y * image.getWidth() + x) * components + c] = components == 1
                            ? raster.getSample(x, y, 0)
                            : image.getRGB(x, y) >> (16 - 8 * c) & 0xFF;
                }
            }
        }
        return result;
    }

    /** {@return the 16-bit samples of a deep read reduced to {@code bits}, as the reader widened them} */
    private static int[] narrow(int[] wide, int bits) {
        var maxval = (1 << bits) - 1;
        var result = new int[wide.length];
        for (var i = 0; i < wide.length; i++) {
            result[i] = (int) Math.round(wide[i] * (double) maxval / 65535);
        }
        return result;
    }

    /** Reads a file through {@link ImageIO#read} and checks that the Smalt reader is the one it reaches. */
    private static BufferedImage read(byte[] file) throws IOException {
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            assertInstanceOf(SmaltImageReader.class, ImageIO.getImageReaders(input).next());
        }
        var image = ImageIO.read(new ByteArrayInputStream(file));
        assertNotNull(image);
        return image;
    }

    /** {@return the JDK's own JPEG reader} */
    private static ImageReader jdkReader() {
        var readers = ImageIO.getImageReadersByFormatName("jpeg");
        while (readers.hasNext()) {
            var reader = readers.next();
            if (!(reader instanceof SmaltImageReader)) {
                return reader;
            }
        }
        throw new AssertionError("no JDK JPEG reader");
    }

    /** Checks that the JDK's reader fails on a file, which is why the Smalt reader serves it. */
    private static void assertJdkFails(byte[] file) throws IOException {
        var reader = jdkReader();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            reader.setInput(input);
            assertThrows(IIOException.class, () -> reader.read(0));
        } finally {
            reader.dispose();
        }
    }

    @Test
    @DisplayName("lossless RGB (SOF3) reads back the source samples exactly")
    void losslessRgb() throws IOException {
        var source = pattern(WIDTH * HEIGHT * 3, 255, 1);
        var jpeg = cjpeg(pnm(3, 255, source), "-lossless", "1", "-rgb");
        assertJdkFails(jpeg);
        var image = read(jpeg);
        assertEquals(WIDTH, image.getWidth());
        assertArrayEquals(source, samples(image, 3));
    }

    @Test
    @DisplayName("16-bit lossless gray reads as a 16-bit image of the source samples")
    void lossless16() throws IOException {
        var source = pattern(WIDTH * HEIGHT, 65535, 2);
        var jpeg = cjpeg(pnm(1, 65535, source), "-lossless", "4", "-precision", "16", "-grayscale");
        assertJdkFails(jpeg);
        var image = read(jpeg);
        assertEquals(BufferedImage.TYPE_USHORT_GRAY, image.getType());
        assertArrayEquals(source, samples(image, 1));
    }

    @Test
    @DisplayName("arithmetic-coded DCT gray (SOF9) reads as djpeg decodes it")
    void arithmeticDct(@TempDir Path directory) throws IOException {
        var jpeg = cjpeg(pnm(1, 255, pattern(WIDTH * HEIGHT, 255, 4)), "-arithmetic", "-grayscale", "-quality", "85");
        assertJdkFails(jpeg);
        assertArrayEquals(djpeg(jpeg, directory), samples(read(jpeg), 1));
    }

    @Test
    @DisplayName("progressive arithmetic-coded DCT gray (SOF10) reads as djpeg decodes it")
    void arithmeticProgressive(@TempDir Path directory) throws IOException {
        var jpeg = cjpeg(pnm(1, 255, pattern(WIDTH * HEIGHT, 255, 5)), "-arithmetic", "-progressive", "-grayscale");
        assertJdkFails(jpeg);
        assertArrayEquals(djpeg(jpeg, directory), samples(read(jpeg), 1));
    }

    @Test
    @DisplayName("libjpeg-turbo's arithmetic-coded testimgari.jpg reads, and the JDK cannot read it")
    void testimgari() throws IOException {
        var jpeg = Files.readAllBytes(Conformance.vector("ljt-testimgari.jpg"));
        assertJdkFails(jpeg);
        var image = read(jpeg);
        assertEquals(227, image.getWidth());
        assertEquals(149, image.getHeight());
    }

    @Test
    @DisplayName("12-bit DCT gray reads as a 16-bit image of the samples djpeg decodes")
    void twelveBit(@TempDir Path directory) throws IOException {
        var jpeg = cjpeg(pnm(1, 4095, pattern(WIDTH * HEIGHT, 4095, 6)), "-precision", "12", "-grayscale");
        assertJdkFails(jpeg);
        var image = read(jpeg);
        assertEquals(BufferedImage.TYPE_USHORT_GRAY, image.getType());
        assertArrayEquals(djpeg(jpeg, directory), narrow(samples(image, 1), 12));
    }

    @Test
    @DisplayName("baseline and progressive 8-bit files stay with the JDK's reader, and smalt-jpeg reads them by name")
    void baselineStaysWithJdk() throws IOException {
        var source = pnm(1, 255, pattern(WIDTH * HEIGHT, 255, 7));
        for (var jpeg : List.of(cjpeg(source, "-grayscale"), cjpeg(source, "-grayscale", "-progressive"))) {
            try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(jpeg))) {
                var first = ImageIO.getImageReaders(input).next();
                assertFalse(first instanceof SmaltImageReader, first.getClass().getName());
            }
            var reader = ImageIO.getImageReadersByFormatName(SmaltImageIo.JPEG).next();
            assertInstanceOf(SmaltImageReader.class, reader);
            try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(jpeg))) {
                reader.setInput(input);
                var image = reader.read(0);
                var jdk = ImageIO.read(new ByteArrayInputStream(jpeg));
                assertEquals(jdk.getWidth(), image.getWidth());
                assertEquals(jdk.getHeight(), image.getHeight());
            } finally {
                reader.dispose();
            }
        }
    }

    @Test
    @DisplayName("canDecodeInput walks the marker segments to the first frame header")
    void canDecodeInput() throws IOException {
        var spi = new JpegImageReaderSpi();
        // SOI, an APP0 segment, then a frame header
        for (var marker : List.of(0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)) {
            assertTrue(spi.canDecodeInput(stream(frame(marker, 8))), Integer.toHexString(marker));
        }
        // a hierarchical image (DHP) and a JPEG-LS frame (SOF55), which Smalt does not decode
        for (var marker : List.of(0xDE, 0xF7)) {
            assertFalse(spi.canDecodeInput(stream(frame(marker, 8))), Integer.toHexString(marker));
        }
        for (var marker : List.of(0xC0, 0xC1, 0xC2)) {
            assertFalse(spi.canDecodeInput(stream(frame(marker, 8))), Integer.toHexString(marker));
            assertTrue(spi.canDecodeInput(stream(frame(marker, 12))), Integer.toHexString(marker) + " 12-bit");
        }
        // a scan before any frame header, a truncated file, another format and a non-stream input
        assertFalse(spi.canDecodeInput(stream(frame(0xDA, 8))));
        assertFalse(spi.canDecodeInput(stream(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})));
        assertFalse(spi.canDecodeInput(stream(new byte[]{(byte) 0x89, 'P', 'N', 'G'})));
        assertFalse(spi.canDecodeInput(new byte[]{(byte) 0xFF, (byte) 0xD8}));
        var input = ImageIO.createImageInputStream(new ByteArrayInputStream(frame(0xC3, 8)));
        assertTrue(spi.canDecodeInput(input));
        assertEquals(0, input.getStreamPosition());
    }

    /** {@return SOI, an APP0 segment with fill bytes before its marker, then a segment of {@code marker}} */
    private static byte[] frame(int marker, int precision) {
        return new byte[]{(byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xE0, 0, 6, 'J', 'F', 'I', 'F',
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) marker, 0, 11, (byte) precision, 0, 8, 0, 8, 1, 1, 0x11, 0};
    }

    private static javax.imageio.stream.ImageInputStream stream(byte[] data) throws IOException {
        return ImageIO.createImageInputStream(new ByteArrayInputStream(data));
    }
}

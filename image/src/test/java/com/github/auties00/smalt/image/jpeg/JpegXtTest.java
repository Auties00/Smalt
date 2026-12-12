package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ProfileColorSpace;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the JPEG XT high dynamic range decoder ({@link JpegDecoder#decodeHdr}) against the reference decoders of
 * the two parts it reads: the files were written and decoded by Trellis Management's ISO/IEC 18477-7 profile B
 * reference codec and by Dolby Laboratories' ISO/IEC 18477-2 JPEG-HDR sample, both on IJG libjpeg 6b
 * (tools/testdata/jpeg-xt/make-vectors.sh), and every sample must equal the reference's single-precision output
 * exactly. Damaged files are rejected with the precise failure.
 */
@DisplayName("JPEG XT")
class JpegXtTest {
    private static final ImageDecoderOptions FLOAT = ImageDecoderOptions.builder().keepChannels(true).build();

    private static byte[] vector(String name) throws IOException {
        return Files.readAllBytes(Conformance.vector(name));
    }

    /**
     * A PFM image, rows top first as both reference decoders write them.
     */
    private record Pfm(int width, int height, int channels, float[] samples) {
        static Pfm parse(byte[] file) {
            var position = 0;
            var fields = new String[4];
            var field = 0;
            var current = new StringBuilder();
            while (field < 4) {
                var c = (char) file[position++];
                if (c == '\n' || c == ' ') {
                    if (!current.isEmpty()) {
                        fields[field++] = current.toString();
                        current.setLength(0);
                    }
                } else {
                    current.append(c);
                }
            }
            var channels = fields[0].equals("PF") ? 3 : 1;
            var width = Integer.parseInt(fields[1]);
            var height = Integer.parseInt(fields[2]);
            var order = Double.parseDouble(fields[3]) < 0 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
            var buffer = ByteBuffer.wrap(file, position, file.length - position).slice().order(order);
            var samples = new float[width * height * channels];
            buffer.asFloatBuffer().get(samples);
            return new Pfm(width, height, channels, samples);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"b-default", "b-reinhard-422", "b-xyz", "b-rcenter-xyz", "b-gray", "b-noise",
            "hdr-default", "hdr-420", "hdr-gray", "hdr-noise"})
    @DisplayName("decodes every sample as the reference decoder does")
    void conformance(String name) throws IOException, MediaException, InterruptedException {
        var reference = Pfm.parse(vector("jpegxt-" + name + ".pfm"));
        var image = JpegDecoder.decodeHdr(MediaSource.of(vector("jpegxt-" + name + ".jpg")), FLOAT).orElseThrow();
        var picture = assertInstanceOf(ChannelFloatPicture.class, image.picture());
        assertEquals(reference.width(), picture.width());
        assertEquals(reference.height(), picture.height());
        assertEquals(reference.channels() == 1 ? PixelLayout.GRAY : PixelLayout.RGB, picture.layout());
        assertEquals(ImageFormat.JPEG, image.format());
        assertArrayEquals(reference.samples(), picture.pixels(), 0f, name);
        var space = image.colorProfile().orElseThrow().colorSpace();
        if (reference.channels() == 1) {
            assertEquals(ProfileColorSpace.GRAY, space);
        } else {
            assertEquals(name.endsWith("xyz") ? ProfileColorSpace.XYZ : ProfileColorSpace.RGB, space, name);
        }
    }

    @Test
    @DisplayName("decodes the base layer of a JPEG XT file as a plain JPEG")
    void baseLayer() throws IOException, MediaException, MediaException.Unsupported, InterruptedException {
        var file = vector("jpegxt-b-default.jpg");
        var image = ImageOps.toRgba(JpegDecoder.decode(MediaSource.of(file)).picture());
        var plain = ImageOps.toRgba(JpegDecoder.decode(MediaSource.of(stripApp11(file))).picture());
        assertEquals(128, image.width());
        assertEquals(85, image.height());
        assertArrayEquals(plain.pixels(), image.pixels());
    }

    @Test
    @DisplayName("finds no high dynamic range image in a plain JPEG")
    void plainJpeg() throws IOException, MediaException, InterruptedException {
        var file = vector("jpegxt-b-default.jpg");
        assertTrue(JpegDecoder.decodeHdr(MediaSource.of(stripApp11(file))).isEmpty());
    }

    @Test
    @DisplayName("converts the floating-point samples to packed RGBA without keepChannels")
    void packed() throws IOException, MediaException, MediaException.Unsupported, InterruptedException {
        var file = vector("jpegxt-hdr-default.jpg");
        var image = JpegDecoder.decodeHdr(MediaSource.of(file)).orElseThrow();
        var picture = assertInstanceOf(RgbaPicture.class, image.picture());
        var floats = (ChannelFloatPicture) JpegDecoder.decodeHdr(MediaSource.of(file), FLOAT).orElseThrow().picture();
        assertArrayEquals(ImageOps.toRgba(floats).pixels(), picture.pixels());
    }

    @Nested
    @DisplayName("damaged files")
    class Damaged {
        @Test
        @DisplayName("a base layer that no longer matches the legacy checksum is malformed")
        void checksum() throws IOException {
            var file = vector("jpegxt-b-default.jpg");
            var edited = file.clone();
            edited[edited.length - 10] ^= 0x01;
            var failure = assertThrows(MediaException.Malformed.class,
                    () -> JpegDecoder.decodeHdr(MediaSource.of(edited), FLOAT));
            assertTrue(failure.getMessage().contains("legacy checksum"), failure.getMessage());
        }

        @Test
        @DisplayName("a JPEG XT file of another profile is unsupported")
        void otherProfile() throws IOException {
            var file = vector("jpegxt-b-default.jpg");
            var at = indexOf(file, "xrxd".getBytes(StandardCharsets.ISO_8859_1));
            var edited = file.clone();
            edited[at + 3] = 'c';
            var failure = assertThrows(MediaException.Unsupported.class,
                    () -> JpegDecoder.decodeHdr(MediaSource.of(edited), FLOAT));
            assertTrue(failure.getMessage().contains("profile B"), failure.getMessage());
        }

        @Test
        @DisplayName("a merging specification that refers to an undefined curve is malformed")
        void undefinedCurve() throws IOException {
            var file = vector("jpegxt-b-default.jpg");
            var at = indexOf(file, "OCON".getBytes(StandardCharsets.ISO_8859_1));
            var edited = file.clone();
            edited[at + 5] = (byte) 0xF0;
            var failure = assertThrows(MediaException.Malformed.class,
                    () -> JpegDecoder.decodeHdr(MediaSource.of(edited), FLOAT));
            assertTrue(failure.getMessage().contains("undefined curve 15"), failure.getMessage());
        }

        @Test
        @DisplayName("a JPEG-HDR file missing a residual segment is malformed")
        void missingResidual() throws IOException {
            var file = vector("jpegxt-hdr-noise.jpg");
            var at = indexOf(file, new byte[]{(byte) 0xFF, (byte) 0xEB, 0, 0, 'D', 'D', 0, 2}, 2, 4);
            var length = (file[at + 2] & 0xFF) << 8 | (file[at + 3] & 0xFF);
            var out = new ByteArrayOutputStream();
            out.write(file, 0, at);
            out.write(file, at + 2 + length, file.length - at - 2 - length);
            var failure = assertThrows(MediaException.Malformed.class,
                    () -> JpegDecoder.decodeHdr(MediaSource.of(out.toByteArray()), FLOAT));
            assertTrue(failure.getMessage().contains("residual segment"), failure.getMessage());
        }

        @Test
        @DisplayName("a JPEG-HDR header without a required field is malformed")
        void missingField() throws IOException {
            var file = vector("jpegxt-hdr-default.jpg");
            var at = indexOf(file, "<nf=".getBytes(StandardCharsets.ISO_8859_1));
            var edited = file.clone();
            edited[at + 1] = 'x';
            var failure = assertThrows(MediaException.Malformed.class,
                    () -> JpegDecoder.decodeHdr(MediaSource.of(edited), FLOAT));
            assertTrue(failure.getMessage().contains("no nf field"), failure.getMessage());
        }

        @Test
        @DisplayName("a JPEG-HDR file of another format version is unsupported")
        void otherVersion() throws IOException {
            var file = vector("jpegxt-hdr-default.jpg");
            var at = indexOf(file, new byte[]{'D', 'D', 0, 1});
            var edited = file.clone();
            edited[at + 5] = 0;
            assertThrows(MediaException.Unsupported.class, () -> JpegDecoder.decodeHdr(MediaSource.of(edited), FLOAT));
        }

        @Test
        @DisplayName("every truncation of a file fails cleanly or decodes")
        void truncations() throws IOException, MediaException, InterruptedException {
            for (var name : new String[]{"jpegxt-b-gray.jpg", "jpegxt-hdr-gray.jpg"}) {
                var file = vector(name);
                for (var length = 0; length < file.length; length += 7) {
                    var cut = Arrays.copyOf(file, length);
                    try {
                        JpegDecoder.decodeHdr(MediaSource.of(cut), FLOAT);
                    } catch (MediaException.Malformed | MediaException.Unsupported expected) {
                        // a clean refusal
                    }
                }
            }
        }
    }

    /**
     * Removes every {@code APP11} segment before the first scan.
     */
    private static byte[] stripApp11(byte[] file) {
        var out = new ByteArrayOutputStream();
        out.write(file, 0, 2);
        var position = 2;
        while ((file[position + 1] & 0xFF) != 0xDA) {
            var length = (file[position + 2] & 0xFF) << 8 | (file[position + 3] & 0xFF);
            if ((file[position + 1] & 0xFF) != 0xEB) {
                out.write(file, position, length + 2);
            }
            position += length + 2;
        }
        out.write(file, position, file.length - position);
        return out.toByteArray();
    }

    private static int indexOf(byte[] data, byte[] pattern) {
        return indexOf(data, pattern, 0, 0);
    }

    /**
     * Finds a pattern, skipping the bytes {@code [skipFrom, skipTo)} of the pattern in the comparison.
     */
    private static int indexOf(byte[] data, byte[] pattern, int skipFrom, int skipTo) {
        search:
        for (var at = 0; at + pattern.length <= data.length; at++) {
            for (var index = 0; index < pattern.length; index++) {
                if ((index < skipFrom || index >= skipTo) && data[at + index] != pattern[index]) {
                    continue search;
                }
            }
            return at;
        }
        throw new AssertionError("pattern not found");
    }
}

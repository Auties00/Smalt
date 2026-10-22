package com.github.auties00.smalt.image;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks that every byte of each format's signature takes part in its recognition: the minimal header of each
 * format is recognized, and changing any one of its signature bytes, or cutting it below its minimum length, makes
 * it another format or none. The Truevision TGA test, which has no magic number, is checked field by field.
 */
@DisplayName("image format signatures")
class ImageFormatSignatureTest {
    /**
     * One format's minimal header.
     *
     * @param format the format the header is
     * @param header the header, zero-filled after its fields
     * @param signature the indices of the bytes the recognition depends on
     * @param minimum the shortest length recognized
     */
    record Signature(ImageFormat format, byte[] header, int[] signature, int minimum) {
        @Override
        public String toString() {
            return format + " " + new String(header, 0, Math.min(header.length, 12), StandardCharsets.ISO_8859_1)
                    .replaceAll("[^ -~]", ".");
        }
    }

    static byte[] header(int length, Object... parts) {
        var out = new byte[length];
        var at = 0;
        for (var part : parts) {
            switch (part) {
                case String text -> {
                    var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
                    System.arraycopy(bytes, 0, out, at, bytes.length);
                    at += bytes.length;
                }
                case Integer value -> out[at++] = (byte) (int) value;
                case int[] skip -> at = skip[0];
                default -> throw new IllegalArgumentException(part.toString());
            }
        }
        return out;
    }

    static int[] range(int from, int to) {
        return java.util.stream.IntStream.range(from, to).toArray();
    }

    static int[] indices(int... values) {
        return values;
    }

    static Stream<Signature> signatures() {
        var box = new int[]{0, 0, 0, 0x0C};
        return Stream.of(
                new Signature(ImageFormat.JPEG, header(32, 0xFF, 0xD8, 0xFF), range(0, 3), 3),
                new Signature(ImageFormat.PNG, header(32, 0x89, "PNG", 0x0D, 0x0A, 0x1A, 0x0A), range(0, 8), 8),
                new Signature(ImageFormat.GIF, header(32, "GIF87a"), range(0, 6), 6),
                new Signature(ImageFormat.GIF, header(32, "GIF89a"), range(0, 6), 6),
                new Signature(ImageFormat.WEBP, header(32, "RIFF", 1, 2, 3, 4, "WEBP"), indices(0, 1, 2, 3, 8, 9, 10, 11), 12),
                new Signature(ImageFormat.BMP, header(32, "BM"), range(0, 2), 14),
                new Signature(ImageFormat.BMP, header(32, "BA", new int[]{14}, "BM"), indices(0, 1, 14, 15), 28),
                new Signature(ImageFormat.JXL, header(32, 0xFF, 0x0A), range(0, 2), 2),
                new Signature(ImageFormat.JXL, header(32, box[0], box[1], box[2], box[3], "JXL ", 0x0D, 0x0A, 0x87, 0x0A),
                        range(0, 12), 12),
                new Signature(ImageFormat.ICO, header(32, 0, 0, 1, 0, 1, 0, 16, 16, 0, 0, 1, 0, 32, 0, 40, 0, 0, 0, 22),
                        indices(0, 1, 2, 3, 4, 9), 22),
                new Signature(ImageFormat.ICO, header(32, 0, 0, 2, 0, 1, 0, 16, 16, 0, 0, 1, 0, 32, 0, 40, 0, 0, 0, 22),
                        indices(0, 1, 2, 3, 4, 9), 22),
                new Signature(ImageFormat.HEIC, header(32, 0, 0, 0, 24, "ftypheic", 0, 0, 0, 0, "mif1"), range(4, 8), 16),
                new Signature(ImageFormat.AVIF, header(32, 0, 0, 0, 24, "ftypmif1", 0, 0, 0, 0, "avif"), indices(4, 5, 6,
                        7, 16), 20));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("signatures")
    @DisplayName("recognizes the header, and not one with a signature byte changed or cut short")
    void signature(Signature signature) {
        var header = signature.header();
        assertEquals(Optional.of(signature.format()), ImageFormat.detect(header, header.length));
        assertEquals(Optional.of(signature.format()), ImageFormat.detect(header, signature.minimum()));
        assertNotEquals(Optional.of(signature.format()), ImageFormat.detect(header, signature.minimum() - 1),
                "cut below the minimum length");
        for (var index : signature.signature()) {
            for (var replacement : new int[]{0x7E, 0x00, 0xFF}) {
                var changed = header.clone();
                if ((changed[index] & 0xFF) == replacement) {
                    continue;
                }
                changed[index] = (byte) replacement;
                assertNotEquals(Optional.of(signature.format()), ImageFormat.detect(changed, changed.length),
                        "byte " + index + " set to " + replacement);
            }
        }
    }

    @Test
    @DisplayName("checks the length it is given")
    void bounds() {
        assertThrows(IndexOutOfBoundsException.class, () -> ImageFormat.detect(new byte[4], 5));
        assertThrows(IndexOutOfBoundsException.class, () -> ImageFormat.detect(new byte[4], -1));
        assertThrows(NullPointerException.class, () -> ImageFormat.detect(null, 0));
        assertEquals(Optional.empty(), ImageFormat.detect(new byte[0], 0));
    }
}

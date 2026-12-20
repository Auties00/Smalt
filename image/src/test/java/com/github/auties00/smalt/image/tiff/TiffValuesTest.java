package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.ValueContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The value types of the TIFF API: the generic tag entries and their range checks, the encoder options and the
 * description of a decoded page, whose equality takes in every setting and attribute.
 */
@DisplayName("TIFF values")
final class TiffValuesTest {
    @Nested
    @DisplayName("tag entries")
    final class Tags {
        @ParameterizedTest(name = "{0}")
        @EnumSource(value = TiffTag.Type.class, names = {"BYTE", "SBYTE", "SHORT", "SSHORT", "LONG", "SLONG",
                "LONG8", "SLONG8"})
        @DisplayName("of integers keep each value at the bounds of its type and refuse one past them")
        void integerBounds(TiffTag.Type type) {
            var bounds = switch (type) {
                case BYTE -> new long[]{0, 0xFF, -1, 0x100};
                case SBYTE -> new long[]{Byte.MIN_VALUE, Byte.MAX_VALUE, Byte.MIN_VALUE - 1, Byte.MAX_VALUE + 1};
                case SHORT -> new long[]{0, 0xFFFF, -1, 0x1_0000};
                case SSHORT -> new long[]{Short.MIN_VALUE, Short.MAX_VALUE, Short.MIN_VALUE - 1, Short.MAX_VALUE + 1};
                case LONG -> new long[]{0, 0xFFFF_FFFFL, -1, 0x1_0000_0000L};
                case SLONG -> new long[]{Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE - 1L,
                        Integer.MAX_VALUE + 1L};
                case LONG8 -> new long[]{0, Long.MAX_VALUE, -1};
                default -> new long[]{Long.MIN_VALUE, Long.MAX_VALUE};
            };
            var tag = TiffTag.ofIntegers(65000, type, bounds[0], bounds[1]);
            assertEquals(2, tag.count());
            assertEquals(2 * type.size(), tag.bytes().length);
            assertArrayEquals(new long[]{bounds[0], bounds[1]}, tag.longs());
            for (var index = 2; index < bounds.length; index++) {
                var outside = bounds[index];
                assertThrows(IllegalArgumentException.class, () -> TiffTag.ofIntegers(65000, type, outside),
                        outside + " does not fit a " + type);
            }
        }

        @Test
        @DisplayName("of integers refuse the types of other values and of sub-directories")
        void integerTypes() {
            for (var type : List.of(TiffTag.Type.ASCII, TiffTag.Type.RATIONAL, TiffTag.Type.FLOAT, TiffTag.Type.IFD)) {
                assertThrows(IllegalArgumentException.class, () -> TiffTag.ofIntegers(700, type, 1), type.name());
            }
        }

        @Test
        @DisplayName("of fractions pair their terms, keep each in range and read as their quotients")
        void rationals() {
            var unsigned = TiffTag.ofRationals(282, TiffTag.Type.RATIONAL, 0xFFFF_FFFFL, 2, 3, 4);
            assertArrayEquals(new double[]{0xFFFF_FFFFL / 2.0, 0.75}, unsigned.doubles());
            var signed = TiffTag.ofRationals(37377, TiffTag.Type.SRATIONAL, Integer.MIN_VALUE, 1, -3, 4);
            assertArrayEquals(new double[]{Integer.MIN_VALUE, -0.75}, signed.doubles());
            assertThrows(IllegalArgumentException.class, () -> TiffTag.ofRationals(282, TiffTag.Type.RATIONAL, 1));
            assertThrows(IllegalArgumentException.class, () -> TiffTag.ofRationals(282, TiffTag.Type.RATIONAL, -1, 1));
            assertThrows(IllegalArgumentException.class,
                    () -> TiffTag.ofRationals(282, TiffTag.Type.RATIONAL, 0x1_0000_0000L, 1));
            assertThrows(IllegalArgumentException.class,
                    () -> TiffTag.ofRationals(282, TiffTag.Type.SRATIONAL, Integer.MAX_VALUE + 1L, 1));
            assertThrows(IllegalArgumentException.class,
                    () -> TiffTag.ofRationals(282, TiffTag.Type.SRATIONAL, Integer.MIN_VALUE - 1L, 1));
            assertThrows(IllegalArgumentException.class, () -> TiffTag.ofRationals(282, TiffTag.Type.SHORT, 1, 2));
        }

        @Test
        @DisplayName("read as numbers in every numeric type, and refuse the reads their type has no meaning for")
        void reads() {
            assertArrayEquals(new double[]{0.5, -2}, TiffTag.ofReals(1, TiffTag.Type.FLOAT, 0.5, -2).doubles());
            assertArrayEquals(new double[]{0.1}, TiffTag.ofReals(1, TiffTag.Type.DOUBLE, 0.1).doubles());
            assertArrayEquals(new double[]{Long.MAX_VALUE}, TiffTag.ofIntegers(1, TiffTag.Type.LONG8, Long.MAX_VALUE)
                    .doubles());
            assertArrayEquals(new double[]{-5, 7}, TiffTag.ofIntegers(1, TiffTag.Type.SSHORT, -5, 7).doubles());
            assertThrows(IllegalArgumentException.class, () -> TiffTag.ofReals(1, TiffTag.Type.LONG, 1));
            var text = TiffTag.ofAscii(270, "a picture");
            assertEquals("a picture", text.text());
            assertThrows(IllegalStateException.class, text::doubles);
            assertThrows(IllegalStateException.class, text::longs);
            var bytes = TiffTag.ofBytes(700, TiffTag.Type.UNDEFINED, new byte[]{'x', 'm', 'p', 0, 'z'});
            assertEquals("xmp", bytes.text());
            assertThrows(IllegalStateException.class, bytes::doubles);
            assertThrows(IllegalStateException.class, TiffTag.ofIntegers(1, TiffTag.Type.SHORT, 1)::text);
            assertThrows(IllegalArgumentException.class, () -> TiffTag.ofBytes(700, TiffTag.Type.SHORT, new byte[2]));
        }

        @Test
        @DisplayName("compare by number, type and stored values")
        void equality() throws Exception {
            ValueContract.check(() -> TiffTag.ofIntegers(700, TiffTag.Type.SHORT, 1, 2), List.of(
                    TiffTag.ofIntegers(701, TiffTag.Type.SHORT, 1, 2),
                    TiffTag.ofIntegers(700, TiffTag.Type.LONG, 1, 2),
                    TiffTag.ofIntegers(700, TiffTag.Type.SHORT, 1, 3)));
        }
    }

    @Nested
    @DisplayName("encoder options")
    final class Options {
        private static TiffEncoderOptions.Builder base() {
            return TiffEncoderOptions.builder().compression(TiffCompression.DEFLATE)
                    .predictor(TiffPredictor.HORIZONTAL).compressionLevel(5).strips(8)
                    .density(PixelDensity.ofDotsPerInch(300)).orientation(Orientation.NORMAL)
                    .colorProfile(ColorProfile.srgb()).tag(TiffTag.ofAscii(305, "smalt"));
        }

        @Test
        @DisplayName("compare, hash and print every setting")
        void equality() throws Exception {
            ValueContract.check(() -> base().build(), List.of(
                    base().compression(TiffCompression.LZW).build(),
                    base().predictor(TiffPredictor.NONE).build(),
                    base().compressionLevel(9).build(),
                    base().planar(true).build(),
                    base().strips(16).build(),
                    base().tiles(16, 16).build(),
                    base().bigEndian(true).build(),
                    base().bigTiff(true).build(),
                    base().density(PixelDensity.ofDotsPerInch(72)).build(),
                    base().automaticDensity().build(),
                    base().orientation(Orientation.ROTATE_180).build(),
                    base().automaticOrientation().build(),
                    base().colorProfile(ColorProfile.adobeRgb()).build(),
                    base().tag(TiffTag.ofAscii(305, "other")).build(),
                    base().noTags().build(),
                    base().overviews(2).build(),
                    base().cloudOptimized(true).build()));
            var text = base().planar(true).build().toString();
            for (var part : List.of("compression=DEFLATE", "predictor=HORIZONTAL", "compressionLevel=5", "planar",
                    "rowsPerStrip=8")) {
                assertTrue(text.contains(part), text + " names " + part);
            }
            assertTrue(base().tiles(16, 32).build().toString().contains("tiles=16x32"));
        }
    }

    @Nested
    @DisplayName("pages")
    final class Pages {
        private static RgbaPicture picture(boolean alpha) {
            var picture = RgbaPicture.allocate(32, 20, alpha);
            var pixels = picture.pixels();
            for (var i = 0; i < pixels.length; i++) {
                pixels[i] = (byte) (i * 7 + (i >> 5));
            }
            return picture;
        }

        private static TiffPage page(byte[] file) throws IOException, MediaException, InterruptedException {
            try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
                return pages.page(0);
            }
        }

        private static TiffPage page(TiffEncoderOptions.Builder options, boolean alpha) throws Exception {
            return page(TiffEncoder.encode(picture(alpha), options.build()));
        }

        @Test
        @DisplayName("of the same file are equal, and differ from the pages of files that differ in one attribute")
        void equality() throws Exception {
            var file = TiffEncoder.encode(picture(false), TiffEncoderOptions.deflate());
            List<TiffPage> variants = new ArrayList<>();
            variants.add(page(TiffEncoderOptions.uncompressed().toBuilder(), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().predictor(TiffPredictor.NONE), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().planar(true), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tiles(16, 16), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().strips(1), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().orientation(Orientation.ROTATE_90), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().density(PixelDensity.ofDotsPerInch(96)),
                    false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().colorProfile(ColorProfile.adobeRgb()), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tag(TiffTag.ofAscii(270, "described")), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tag(TiffTag.ofAscii(285, "named")), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tag(TiffTag.ofAscii(305, "software")), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tag(TiffTag.ofAscii(306, "2026:12:20 00:00:00")),
                    false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tag(TiffTag.ofAscii(271, "make")), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().tag(TiffTag.ofAscii(272, "model")), false));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder(), true));
            variants.add(page(TiffEncoderOptions.deflate().toBuilder().depth(TiffEncoderOptions.Depth.SIXTEEN),
                    false));
            ValueContract.check(() -> page(file), variants);
            var text = page(file).toString();
            assertTrue(text.contains("width=32") && text.contains("height=20") && text.contains("rowsPerStrip="), text);
            assertTrue(page(TiffEncoderOptions.deflate().toBuilder().tiles(16, 16), false).toString()
                    .contains("tiles=16x16"));
        }
    }
}

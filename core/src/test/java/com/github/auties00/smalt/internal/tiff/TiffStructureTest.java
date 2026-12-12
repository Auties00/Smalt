package com.github.auties00.smalt.internal.tiff;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.io.MediaSource;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the shared TIFF structure reader: headers, directories under the strict policy of the
 * TIFF image reader and the lenient policy of the raw and EXIF readers, value decoding, and the
 * EXIF orientation rule. The differences between the readers the walker replaces are pinned here:
 * unknown field types, entry caps, truncated directories and out-of-range values.
 */
class TiffStructureTest {
    /** Builds a classic TIFF structure with one directory at offset 8 and its values after it. */
    private static final class Builder {
        private final boolean little;
        private final List<Object[]> entries = new ArrayList<>();
        private long next;

        Builder(boolean little) {
            this.little = little;
        }

        Builder entry(int tag, int type, long valueCount, long value) {
            entries.add(new Object[]{tag, type, valueCount, value});
            return this;
        }

        Builder entry(int tag, int type, long valueCount, byte[] outOfLine) {
            entries.add(new Object[]{tag, type, valueCount, outOfLine});
            return this;
        }

        Builder next(long next) {
            this.next = next;
            return this;
        }

        /** Builds the structure, declaring {@code declared} entries whatever the number written. */
        byte[] build(int declared) {
            var out = new ByteArrayOutputStream();
            out.write(little ? 'I' : 'M');
            out.write(little ? 'I' : 'M');
            put(out, 42, 2);
            put(out, 8, 4);
            put(out, declared, 2);
            var dataStart = 8 + 2 + 12L * entries.size() + 4;
            var data = new ByteArrayOutputStream();
            for (var entry : entries) {
                put(out, (int) entry[0], 2);
                put(out, (int) entry[1], 2);
                put(out, (long) entry[2], 4);
                if (entry[3] instanceof byte[] bytes) {
                    put(out, dataStart + data.size(), 4);
                    data.writeBytes(bytes);
                } else {
                    put(out, (long) entry[3], 4);
                }
            }
            put(out, next, 4);
            out.writeBytes(data.toByteArray());
            return out.toByteArray();
        }

        private void put(ByteArrayOutputStream out, long value, int size) {
            for (var i = 0; i < size; i++) {
                var shift = little ? 8 * i : 8 * (size - 1 - i);
                out.write((int) (value >>> shift));
            }
        }
    }

    @Nested
    @DisplayName("TiffHeader")
    class Headers {
        @Test
        @DisplayName("reads classic and BigTIFF headers and rejects other bytes")
        void headers() throws IOException, MediaException.Unsupported.Feature, InterruptedException {
            assertEquals(new TiffHeader(true, false, 8), TiffHeader.parse(new byte[]{'I', 'I', 42, 0, 8, 0, 0, 0}, 0, 8));
            var bigEndian = MediaSource.of(new byte[]{1, 'M', 'M', 0, 42, 0, 0, 0, 16});
            assertEquals(new TiffHeader(false, false, 16), TiffHeader.read(Input.of(bigEndian), 1));
            var big = new byte[]{'I', 'I', 43, 0, 8, 0, 0, 0, 16, 0, 0, 0, 0, 0, 0, 0};
            var header = TiffHeader.parse(big, 0, big.length);
            assertTrue(header.big());
            assertEquals(16, header.firstIfd());
            assertEquals(20, header.entrySize());
            assertEquals(8, header.fieldSize());
            assertNull(TiffHeader.parse(new byte[]{'I', 'M', 42, 0, 8, 0, 0, 0}, 0, 8));
            assertNull(TiffHeader.parse(new byte[]{'I', 'I', 41, 0, 8, 0, 0, 0}, 0, 8));
            assertNull(TiffHeader.parse(Arrays.copyOf(big, 12), 0, 12));
            assertNull(TiffHeader.read(Input.of(MediaSource.of(new byte[4])), 0));
            big[4] = 4;
            assertThrows(MediaException.Unsupported.class, () -> TiffHeader.parse(big, 0, big.length));
        }
    }

    @Nested
    @DisplayName("Ifd")
    class Directories {
        @ParameterizedTest(name = "little endian {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("reads inline and out-of-line values of every integer and numeric type")
        void values(boolean little) throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var bytes = new Builder(little)
                    .entry(256, TiffTypes.SHORT, 1, little ? 640 : 640L << 16)
                    .entry(257, TiffTypes.LONG, 1, 480)
                    .entry(258, TiffTypes.SHORT, 3, new byte[6])
                    .entry(282, TiffTypes.RATIONAL, 1, rationalBytes(little, 72, 1))
                    .entry(305, TiffTypes.ASCII, 4, little ? 0x00636261L : 0x61626300L)
                    .entry(9, TiffTypes.SSHORT, 1, little ? 0xFFFE : 0xFFFEL << 16)
                    .next(0)
                    .build(6);
            var input = Input.of(MediaSource.of(bytes));
            var header = TiffHeader.read(input, 0);
            var ifd = Ifd.read(input, 0, header, header.firstIfd(), Ifd.Policy.STRICT, MediaLimits.DEFAULT);
            assertEquals(6, ifd.count());
            assertEquals(0, ifd.next());
            assertEquals(640, ifd.firstInteger(ifd.find(256), -1));
            assertEquals(480, ifd.firstInteger(ifd.find(257), -1));
            assertArrayEquals(new long[]{0, 0, 0}, ifd.integers(ifd.find(258), MediaLimits.DEFAULT));
            assertFalse(ifd.isInline(ifd.find(258)));
            assertTrue(ifd.isInline(ifd.find(256)));
            var rationalIndex = ifd.find(282);
            assertEquals(72.0, TiffTypes.number(ifd.value(rationalIndex, MediaLimits.DEFAULT), 0, TiffTypes.RATIONAL, little));
            assertEquals("abc", new String(ifd.value(ifd.find(305), MediaLimits.DEFAULT), 0, 3));
            assertEquals(-2, ifd.firstInteger(ifd.find(9), 0));
            assertEquals(8 + 2 + 8, ifd.valuePosition(ifd.find(256)));
            assertEquals(ifd.valueOffset(ifd.find(258)), ifd.valuePosition(ifd.find(258)));
            assertThrows(MediaException.Malformed.class, () -> ifd.integers(rationalIndex, MediaLimits.DEFAULT));
            assertSame(header, ifd.header());
        }

        @Test
        @DisplayName("the strict policy hides entries of an unknown type, the lenient one reads them as bytes")
        void unknownTypes() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var bytes = new Builder(true).entry(700, 99, 3, 0x00030201L).build(1);
            var input = Input.of(MediaSource.of(bytes));
            var header = TiffHeader.read(input, 0);
            var strict = Ifd.read(input, 0, header, 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT);
            assertEquals(-1, strict.find(700));
            assertEquals(-1, strict.byteLength(0));
            assertThrows(MediaException.Malformed.class, () -> strict.value(0, MediaLimits.DEFAULT));
            var lenient = Ifd.read(input, 0, header, 8, Ifd.Policy.LENIENT, MediaLimits.DEFAULT);
            assertEquals(0, lenient.find(700));
            assertArrayEquals(new byte[]{1, 2, 3}, lenient.value(0, MediaLimits.DEFAULT));
        }

        @Test
        @DisplayName("the strict policy rejects a truncated directory, the lenient one keeps its whole entries")
        void truncated() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var bytes = new Builder(true).entry(1, TiffTypes.SHORT, 1, 5).entry(2, TiffTypes.SHORT, 1, 6)
                    .entry(3, TiffTypes.SHORT, 1, 7).next(8).build(3);
            var cut = Arrays.copyOf(bytes, 8 + 2 + 12 * 2 + 5);
            var input = Input.of(MediaSource.of(cut));
            var header = TiffHeader.read(input, 0);
            assertThrows(MediaException.Malformed.class, () -> Ifd.read(input, 0, header, 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT));
            var lenient = Ifd.read(input, 0, header, 8, Ifd.Policy.LENIENT, MediaLimits.DEFAULT);
            assertEquals(2, lenient.count());
            assertEquals(0, lenient.next());
            var whole = Ifd.read(Input.of(MediaSource.of(bytes)), 0, header, 8, Ifd.Policy.STRICT,
                    MediaLimits.DEFAULT);
            assertEquals(8, whole.next());
        }

        @Test
        @DisplayName("bounds the declared entry count by the limits")
        void entryCap() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var bytes = new Builder(true).build(5000);
            var input = Input.of(MediaSource.of(Arrays.copyOf(bytes, bytes.length + 5000 * 12)));
            var header = TiffHeader.read(input, 0);
            var exceeded = assertThrows(MediaException.LimitExceeded.class, () -> Ifd.read(input, 0, header, 8,
                    Ifd.Policy.LENIENT, MediaLimits.builder().maxEntries(4999).build()));
            assertEquals(MediaException.LimitExceeded.Limit.ENTRIES, exceeded.limit());
            assertEquals(5000, exceeded.requested());
            assertEquals(Ifd.read(input, 0, header, 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT).next(),
                    Ifd.next(input, 0, header, 8, MediaLimits.DEFAULT));
            assertEquals(5000, Ifd.read(input, 0, header, 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT).count());
        }

        @Test
        @DisplayName("rejects directories and values outside the input and values over the byte limit")
        void bounds() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var bytes = new Builder(false).entry(1, TiffTypes.BYTE, 100, 4000).build(1);
            var input = Input.of(MediaSource.of(bytes));
            var header = TiffHeader.read(input, 0);
            assertThrows(MediaException.Malformed.class, () -> Ifd.read(input, 0, header, bytes.length, Ifd.Policy.STRICT, MediaLimits.DEFAULT));
            assertThrows(MediaException.Malformed.class, () -> Ifd.read(input, 0, header, -1, Ifd.Policy.STRICT, MediaLimits.DEFAULT));
            var ifd = Ifd.read(input, 0, header, 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT);
            assertThrows(MediaException.Malformed.class, () -> ifd.value(0, MediaLimits.DEFAULT));
            var large = new Builder(false).entry(1, TiffTypes.BYTE, 64, new byte[64]).build(1);
            var limited = Ifd.read(Input.of(MediaSource.of(large)), 0, header, 8, Ifd.Policy.LENIENT, MediaLimits.DEFAULT);
            assertThrows(MediaException.LimitExceeded.class,
                    () -> limited.value(0, MediaLimits.builder().maxBytes(32).build()));
            assertThrows(IllegalArgumentException.class, () -> new Ifd.Policy(true, 2));
            // a count that runs past the end of the input invalidates the first value too, although its bytes exist
            var counted = new Builder(true).entry(262, TiffTypes.SHORT, 0x7FFF0001L, 4).build(1);
            var countedInput = Input.of(MediaSource.of(counted));
            var countedIfd = Ifd.read(countedInput, 0, TiffHeader.read(countedInput, 0), 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT);
            assertThrows(MediaException.Malformed.class, () -> countedIfd.firstInteger(0, -1));
            var listed = new Builder(true).entry(262, TiffTypes.SHORT, 3, new byte[]{2, 0, 0, 0, 0, 0}).build(1);
            var listedInput = Input.of(MediaSource.of(listed));
            assertEquals(2, Ifd.read(listedInput, 0, TiffHeader.read(listedInput, 0), 8, Ifd.Policy.STRICT, MediaLimits.DEFAULT)
                    .firstInteger(0, -1));
        }

        @Test
        @DisplayName("resolves offsets against a base, as an EXIF block inside a file is read")
        void base() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var structure = new Builder(true).entry(1, TiffTypes.BYTE, 6, new byte[]{1, 2, 3, 4, 5, 6}).build(1);
            var file = new byte[100 + structure.length];
            System.arraycopy(structure, 0, file, 100, structure.length);
            var input = Input.of(MediaSource.of(file));
            var header = TiffHeader.read(input, 100);
            var ifd = Ifd.read(input, 100, header, header.firstIfd(), Ifd.Policy.LENIENT, MediaLimits.DEFAULT);
            assertEquals(100, ifd.base());
            assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, ifd.value(0, MediaLimits.DEFAULT));
            assertEquals(100 + ifd.valueOffset(0), ifd.valuePosition(0));
        }

        private static byte[] rationalBytes(boolean little, long numerator, long denominator) {
            var out = new byte[8];
            for (var i = 0; i < 4; i++) {
                var shift = little ? 8 * i : 8 * (3 - i);
                out[i] = (byte) (numerator >>> shift);
                out[4 + i] = (byte) (denominator >>> shift);
            }
            return out;
        }
    }

    @Nested
    @DisplayName("TiffExif")
    class Exif {
        @ParameterizedTest(name = "little endian {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("reads SHORT and LONG orientations from 1 to 8, inline or not, and NORMAL otherwise")
        void rule(boolean little) throws MediaException.Unsupported.Feature {
            assertEquals(Orientation.ofExif(6), TiffExif.orientation(exif(little, TiffTypes.SHORT, 1, 6), 0));
            assertEquals(Orientation.ofExif(3), TiffExif.orientation(exif(little, TiffTypes.LONG, 1, 3), 0));
            assertEquals(Orientation.NORMAL, TiffExif.orientation(exif(little, TiffTypes.SHORT, 1, 9), 0));
            assertEquals(Orientation.NORMAL, TiffExif.orientation(exif(little, TiffTypes.LONG, 1, 0x10006), 0));
            assertEquals(Orientation.NORMAL, TiffExif.orientation(exif(little, TiffTypes.BYTE, 1, 6), 0));
            assertEquals(Orientation.NORMAL, TiffExif.orientation(exif(little, TiffTypes.SHORT, 0, 6), 0));
            var outOfLine = new Builder(little).entry(TiffExif.ORIENTATION, TiffTypes.SHORT, 3,
                    little ? new byte[]{8, 0, 1, 0, 1, 0} : new byte[]{0, 8, 0, 1, 0, 1}).build(1);
            assertEquals(Orientation.ofExif(8), TiffExif.orientation(outOfLine, 0));
        }

        @Test
        @DisplayName("reads a structure at an offset, behind the Exif identifier, and tolerates damage")
        void placement() throws MediaException.Unsupported.Feature {
            var tiff = exif(false, TiffTypes.SHORT, 1, 5);
            var block = new byte[6 + tiff.length];
            block[0] = 'E';
            block[1] = 'x';
            block[2] = 'i';
            block[3] = 'f';
            System.arraycopy(tiff, 0, block, 6, tiff.length);
            assertEquals(6, TiffExif.prefixLength(block, 0));
            assertEquals(Orientation.ofExif(5), TiffExif.orientation(block, 6));
            assertArrayEquals(tiff, TiffExif.stripExifPrefix(block));
            assertSame(tiff, TiffExif.stripExifPrefix(tiff));
            assertEquals(Orientation.NORMAL, TiffExif.orientation(Arrays.copyOf(tiff, 20), 0));
            assertEquals(Orientation.NORMAL, TiffExif.orientation(new byte[3], 0));
            var badOffset = tiff.clone();
            badOffset[7] = 4;
            assertEquals(Orientation.NORMAL, TiffExif.orientation(badOffset, 0));
        }

        @ParameterizedTest(name = "little endian {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("reads the resolution and its unit, inches when the unit is absent")
        void density(boolean little) throws MediaException.Unsupported.Feature {
            var dpi = new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, rational(little, 601, 2))
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, rational(little, 150, 1)).build(2);
            assertEquals(PixelDensity.ofDotsPerInch(300.5, 150), TiffExif.density(dpi, 0));
            for (var unit : new int[]{1, 2, 3}) {
                var tiff = new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, rational(little, 72, 1))
                        .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, rational(little, 36, 1))
                        .entry(TiffExif.RESOLUTION_UNIT, TiffTypes.SHORT, 1, little ? unit : (long) unit << 16)
                        .build(3);
                var expected = switch (unit) {
                    case 1 -> PixelDensity.ofAspectRatio(72, 36);
                    case 2 -> PixelDensity.ofDotsPerInch(72, 36);
                    default -> PixelDensity.ofDotsPerCentimeter(72, 36);
                };
                assertEquals(expected, TiffExif.density(tiff, 0), "unit " + unit);
            }
            var integers = new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.LONG, 1, 96)
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.LONG, 1, 96).build(2);
            assertEquals(PixelDensity.ofDotsPerInch(96), TiffExif.density(integers, 0));
        }

        @ParameterizedTest(name = "little endian {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("gives no resolution for a missing or zero value, an unknown unit, text, or damage")
        void noDensity(boolean little) throws MediaException.Unsupported.Feature {
            var x = rational(little, 72, 1);
            assertNull(TiffExif.density(new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .build(1), 0));
            assertNull(TiffExif.density(new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, rational(little, 0, 1)).build(2), 0));
            assertNull(TiffExif.density(new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, rational(little, 72, 0)).build(2), 0));
            assertNull(TiffExif.density(new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.RESOLUTION_UNIT, TiffTypes.SHORT, 1, little ? 4 : 4L << 16).build(3), 0));
            assertNull(TiffExif.density(new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.ASCII, 4,
                    new byte[]{'7', '2', 0, 0}).entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, x).build(2), 0));
            assertNull(TiffExif.density(new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.RESOLUTION_UNIT, TiffTypes.RATIONAL, 1, x).build(3), 0));
            var whole = new Builder(little).entry(TiffExif.X_RESOLUTION, TiffTypes.RATIONAL, 1, x)
                    .entry(TiffExif.Y_RESOLUTION, TiffTypes.RATIONAL, 1, x).build(2);
            assertNull(TiffExif.density(Arrays.copyOf(whole, whole.length - 4), 0));
            assertNull(TiffExif.density(new byte[5], 0));
            assertEquals(PixelDensity.ofDotsPerInch(72), TiffExif.density(whole, 0));
        }

        private static byte[] rational(boolean little, long numerator, long denominator) {
            var bytes = new byte[8];
            for (var i = 0; i < 4; i++) {
                var shift = little ? 8 * i : 8 * (3 - i);
                bytes[i] = (byte) (numerator >>> shift);
                bytes[4 + i] = (byte) (denominator >>> shift);
            }
            return bytes;
        }

        private static byte[] exif(boolean little, int type, long count, long value) {
            var field = type == TiffTypes.SHORT || type == TiffTypes.BYTE
                    ? (little ? value : value << (type == TiffTypes.BYTE ? 24 : 16))
                    : value;
            return new Builder(little).entry(0x0100, TiffTypes.LONG, 1, 640).entry(TiffExif.ORIENTATION, type, count, field)
                    .build(2);
        }
    }
}

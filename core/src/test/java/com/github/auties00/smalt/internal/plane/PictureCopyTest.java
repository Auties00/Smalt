package com.github.auties00.smalt.internal.plane;

import com.github.auties00.smalt.image.Channel16Picture;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

@DisplayName("PictureCopy")
class PictureCopyTest {
    private static final SplittableRandom RANDOM = new SplittableRandom(7);

    private static void fill(byte[] data) {
        RANDOM.nextBytes(data);
    }

    private static void fill(short[] data) {
        for (var i = 0; i < data.length; i++) {
            data[i] = (short) RANDOM.nextInt(1 << 10);
        }
    }

    private static void fill(float[] data) {
        for (var i = 0; i < data.length; i++) {
            data[i] = (float) RANDOM.nextDouble();
        }
    }

    /** Asserts that the first {@code length} samples of each of {@code rows} rows are equal. */
    private static void assertRows(Object expected, int expectedStride, Object actual, int actualStride, int length,
                                   int rows) {
        for (var row = 0; row < rows; row++) {
            for (var i = 0; i < length; i++) {
                assertEquals(Array.get(expected, row * expectedStride + i), Array.get(actual, row * actualStride + i),
                        "row " + row + ", sample " + i);
            }
        }
    }

    private static void assertSameYuv(YuvPicture a, YuvPicture b) {
        assertRows(a.y(), a.yStride(), b.y(), b.yStride(), a.width(), a.height());
        if (a.chromaFormat().hasChroma()) {
            assertRows(a.u(), a.uvStride(), b.u(), b.uvStride(), a.chromaWidth(), a.chromaHeight());
            assertRows(a.v(), a.uvStride(), b.v(), b.uvStride(), a.chromaWidth(), a.chromaHeight());
        }
        if (a.hasAlpha()) {
            assertRows(a.alpha(), a.alphaStride(), b.alpha(), b.alphaStride(), a.width(), a.height());
        }
    }

    private static void assertSameYuv(Yuv16Picture a, Yuv16Picture b) {
        assertRows(a.y(), a.yStride(), b.y(), b.yStride(), a.width(), a.height());
        if (a.chromaFormat().hasChroma()) {
            assertRows(a.u(), a.uvStride(), b.u(), b.uvStride(), a.chromaWidth(), a.chromaHeight());
            assertRows(a.v(), a.uvStride(), b.v(), b.uvStride(), a.chromaWidth(), a.chromaHeight());
        }
        if (a.hasAlpha()) {
            assertRows(a.alpha(), a.alphaStride(), b.alpha(), b.alphaStride(), a.width(), a.height());
        }
    }

    /** Copies into each candidate in turn: the first, of the source's shape, is reused; the others are not. */
    private static void assertRecycles(Picture source, Picture same, List<Picture> others, Runnable compare) {
        var fresh = PictureCopy.copy(source, null);
        assertNotSame(source, fresh);
        assertSame(same, PictureCopy.copy(source, same), "a recycled picture of the same shape is reused");
        for (var other : others) {
            assertNotSame(other, PictureCopy.copy(source, other), "a picture of another shape is not reused: " + other);
        }
        compare.run();
    }

    @Nested
    @DisplayName("Y'CbCr")
    class Yuv {
        @Test
        @DisplayName("copies every plane, and reuses only a picture of the same size, format, alpha and color")
        void eightBit() {
            for (var format : List.of(ChromaFormat.YUV420, ChromaFormat.MONOCHROME)) {
                var source = YuvPicture.allocate(6, 4, format, true, ColorInfo.BT709_LIMITED);
                fill(source.y());
                fill(source.alpha());
                if (format.hasChroma()) {
                    fill(source.u());
                    fill(source.v());
                }
                var same = YuvPicture.allocate(6, 4, format, true, ColorInfo.BT709_LIMITED);
                assertRecycles(source, same, List.of(
                        YuvPicture.allocate(8, 4, format, true, ColorInfo.BT709_LIMITED),
                        YuvPicture.allocate(6, 2, format, true, ColorInfo.BT709_LIMITED),
                        YuvPicture.allocate(6, 4, ChromaFormat.YUV444, true, ColorInfo.BT709_LIMITED),
                        YuvPicture.allocate(6, 4, format, false, ColorInfo.BT709_LIMITED),
                        YuvPicture.allocate(6, 4, format, true, ColorInfo.BT601_LIMITED),
                        RgbaPicture.allocate(6, 4, true)), () -> assertSameYuv(source, same));
            }
        }

        @Test
        @DisplayName("copies every 16-bit plane, and reuses only a picture of the same shape and bit depth")
        void sixteenBit() {
            var source = Yuv16Picture.allocate(6, 4, ChromaFormat.YUV422, 10, true, ColorInfo.BT709_LIMITED);
            fill(source.y());
            fill(source.u());
            fill(source.v());
            fill(source.alpha());
            var same = Yuv16Picture.allocate(6, 4, ChromaFormat.YUV422, 10, true, ColorInfo.BT709_LIMITED);
            assertRecycles(source, same, List.of(
                    Yuv16Picture.allocate(4, 4, ChromaFormat.YUV422, 10, true, ColorInfo.BT709_LIMITED),
                    Yuv16Picture.allocate(6, 6, ChromaFormat.YUV422, 10, true, ColorInfo.BT709_LIMITED),
                    Yuv16Picture.allocate(6, 4, ChromaFormat.YUV420, 10, true, ColorInfo.BT709_LIMITED),
                    Yuv16Picture.allocate(6, 4, ChromaFormat.YUV422, 12, true, ColorInfo.BT709_LIMITED),
                    Yuv16Picture.allocate(6, 4, ChromaFormat.YUV422, 10, false, ColorInfo.BT709_LIMITED),
                    Yuv16Picture.allocate(6, 4, ChromaFormat.YUV422, 10, true, ColorInfo.BT601_LIMITED),
                    YuvPicture.allocate(6, 4, ChromaFormat.YUV422, true, ColorInfo.BT709_LIMITED)), () -> assertSameYuv(source, same));
            var monochrome = Yuv16Picture.allocate(3, 3, ChromaFormat.MONOCHROME, 12, false, ColorInfo.JPEG);
            fill(monochrome.y());
            assertSameYuv(monochrome, (Yuv16Picture) PictureCopy.copy(monochrome, null));
        }
    }

    @Nested
    @DisplayName("packed RGBA")
    class Rgba {
        @Test
        @DisplayName("copies the pixels, and reuses only a picture of the same size and alpha")
        void packed() {
            var source = RgbaPicture.allocate(5, 3, true);
            fill(source.pixels());
            var same = RgbaPicture.allocate(5, 3, true);
            assertRecycles(source, same, List.of(RgbaPicture.allocate(4, 3, true), RgbaPicture.allocate(5, 2, true),
                    RgbaPicture.allocate(5, 3, false), Rgba16Picture.allocate(5, 3, true)),
                    () -> assertRows(source.pixels(), source.stride(), same.pixels(), same.stride(), 20, 3));
            var wide = Rgba16Picture.allocate(5, 3, false);
            fill(wide.pixels());
            var sameWide = Rgba16Picture.allocate(5, 3, false);
            assertRecycles(wide, sameWide, List.of(Rgba16Picture.allocate(6, 3, false),
                    Rgba16Picture.allocate(5, 4, false), Rgba16Picture.allocate(5, 3, true),
                    RgbaPicture.allocate(5, 3, false)), () -> assertRows(wide.pixels(), wide.stride(), sameWide.pixels(), sameWide.stride(), 20, 3));
        }
    }

    @Nested
    @DisplayName("channel pictures")
    class Channels {
        @Test
        @DisplayName("copies the samples of each sample type, and reuses only a picture of the same type, size and layout")
        void channels() {
            var eight = Channel8Picture.allocate(4, 3, PixelLayout.CMYK);
            fill(eight.pixels());
            var sameEight = Channel8Picture.allocate(4, 3, PixelLayout.CMYK);
            assertRecycles(eight, sameEight, List.of(Channel16Picture.allocate(4, 3, PixelLayout.CMYK),
                    Channel8Picture.allocate(5, 3, PixelLayout.CMYK), Channel8Picture.allocate(4, 2, PixelLayout.CMYK),
                    Channel8Picture.allocate(4, 3, PixelLayout.RGBA)),
                    () -> assertRows(eight.pixels(), eight.stride(), sameEight.pixels(), sameEight.stride(), 16, 3));
            var sixteen = Channel16Picture.allocate(4, 3, PixelLayout.GRAY_ALPHA);
            fill(sixteen.pixels());
            var sixteenCopy = (Channel16Picture) PictureCopy.copy(sixteen, null);
            assertRows(sixteen.pixels(), sixteen.stride(), sixteenCopy.pixels(), sixteenCopy.stride(), 8, 3);
            var floating = ChannelFloatPicture.allocate(4, 3, PixelLayout.RGB);
            fill(floating.pixels());
            var sameFloating = ChannelFloatPicture.allocate(4, 3, PixelLayout.RGB);
            assertSame(sameFloating, PictureCopy.copy(floating, sameFloating));
            assertRows(floating.pixels(), floating.stride(), sameFloating.pixels(), sameFloating.stride(), 12, 3);
            var floatingCopy = (ChannelFloatPicture) PictureCopy.copy(floating, null);
            assertRows(floating.pixels(), floating.stride(), floatingCopy.pixels(), floatingCopy.stride(), 12, 3);
        }
    }
}

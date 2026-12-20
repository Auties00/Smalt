package com.github.auties00.smalt.image.png;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.color.RenderingIntent;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.ValueContract;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSink;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the options convention on {@link PngEncoderOptions} and the encoder entry points that
 * take no options, take any picture, or write to a sink.
 */
@DisplayName("PngEncoderOptions")
class PngEncoderOptionsTest {
    private static RgbaPicture gradient() {
        var picture = RgbaPicture.allocate(29, 17, true);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i += 4) {
            pixels[i] = (byte) i;
            pixels[i + 1] = (byte) (i >> 2);
            pixels[i + 2] = (byte) (i * 3);
            pixels[i + 3] = (byte) (200 + (i & 31));
        }
        return picture;
    }

    @Test
    @DisplayName("defaults are level 6 with adaptive filtering")
    void defaults() throws MediaException.Unsupported {
        var defaults = PngEncoderOptions.defaults();
        assertEquals(6, defaults.compressionLevel());
        assertEquals(PngEncoderOptions.Filter.ADAPTIVE, defaults.filter());
        assertEquals(defaults, PngEncoderOptions.builder().build());
    }

    @Test
    @DisplayName("withers, builders and value equality")
    void convention() throws MediaException.Unsupported {
        var base = PngEncoderOptions.defaults();
        var changed = base.toBuilder().compressionLevel(9).filter(PngEncoderOptions.Filter.PAETH).build();
        assertEquals(6, base.compressionLevel());
        assertEquals(9, changed.compressionLevel());
        assertEquals(PngEncoderOptions.Filter.PAETH, changed.filter());
        assertNotEquals(base, changed);
        var built = PngEncoderOptions.builder().compressionLevel(9).filter(PngEncoderOptions.Filter.PAETH).build();
        assertEquals(changed, built);
        assertEquals(changed.hashCode(), built.hashCode());
        assertEquals(built, built.toBuilder().build());
        assertEquals("PngEncoderOptions[compressionLevel=9, filter=PAETH]", built.toString());
    }

    @ParameterizedTest(name = "level {0}")
    @ValueSource(ints = {-1, 10})
    @DisplayName("rejects a compression level outside 0..9")
    void rejectsLevel(int level) {
        assertThrows(IllegalArgumentException.class, () -> PngEncoderOptions.builder().compressionLevel(level).build());
        assertThrows(IllegalArgumentException.class, () -> PngEncoderOptions.builder().compressionLevel(level).build());
    }

    @Test
    @DisplayName("rejects a null filter")
    void rejectsFilter() {
        assertThrows(NullPointerException.class, () -> PngEncoderOptions.builder().filter(null).build());
    }

    @Test
    @DisplayName("encode without options and encode to a sink write the bytes of the defaults")
    void entryPoints() throws Exception {
        var picture = gradient();
        var expected = PngEncoder.encode(picture, PngEncoderOptions.defaults());
        assertArrayEquals(expected, PngEncoder.encode(picture));
        var sink = MediaSink.memory();
        PngEncoder.encode(picture, PngEncoderOptions.defaults(), sink);
        assertArrayEquals(expected, sink.toByteArray());
    }

    @Test
    @DisplayName("a planar picture encodes as its RGBA conversion")
    void planar() throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var yuv = ImageOps.toYuv(gradient(), ChromaFormat.YUV420, ColorInfo.JPEG);
        assertArrayEquals(PngEncoder.encode(ImageOps.toRgba(yuv)), PngEncoder.encode(yuv));
    }

    /**
     * {@return options with every setting that can stand together given: all but the sRGB intent}
     */
    private static PngEncoderOptions.Builder full() {
        return PngEncoderOptions.builder().compressionLevel(3).filter(PngEncoderOptions.Filter.UP)
                .colorProfile(ColorProfile.srgb()).interlaced(true).significantBits(12).gamma(0.45455)
                .chromaticities(PngChromaticities.ofSrgb()).density(PixelDensity.ofDotsPerInch(300))
                .exif(new byte[]{1, 2, 3}).xmp(new byte[]{4, 5});
    }

    @Test
    @DisplayName("equality, hash codes and text take in every setting")
    void equality() throws Exception {
        var other = new PngChromaticities(new Chromaticity(0.3127, 0.329), new Chromaticity(0.68, 0.32),
                new Chromaticity(0.265, 0.69), new Chromaticity(0.15, 0.06));
        ValueContract.check(() -> full().build(), List.of(
                full().compressionLevel(9).build(),
                full().filter(PngEncoderOptions.Filter.PAETH).build(),
                full().colorProfile(ColorProfile.adobeRgb()).build(),
                full().noColorProfile().build(),
                full().interlaced(false).build(),
                full().significantBits(8).build(),
                full().noSignificantBits().build(),
                full().gamma(1 / 2.2).build(),
                full().noGamma().build(),
                full().chromaticities(other).build(),
                full().noChromaticities().build(),
                full().density(PixelDensity.ofDotsPerInch(72)).build(),
                full().noDensity().build(),
                full().exif(new byte[]{1, 2, 4}).build(),
                full().noExif().build(),
                full().xmp(new byte[]{4, 6}).build(),
                full().noXmp().build()));
        var intent = PngEncoderOptions.builder().srgbIntent(RenderingIntent.PERCEPTUAL);
        ValueContract.check(intent::build, List.of(
                PngEncoderOptions.builder().srgbIntent(RenderingIntent.RELATIVE_COLORIMETRIC).build(),
                intent.build().toBuilder().noSrgbIntent().build()));
        var text = full().build().toString();
        for (var part : List.of("compressionLevel=3", "filter=UP", "colorProfile=", "interlaced", "significantBits=12",
                "gamma=0.45455", "chromaticities=", "density=", "exif=3 bytes", "xmp=2 bytes")) {
            assertTrue(text.contains(part), text + " names " + part);
        }
        assertTrue(intent.build().toString().contains("srgbIntent=PERCEPTUAL"));
    }

    @Test
    @DisplayName("APNG options compare, hash and print every setting")
    void apngEquality() throws Exception {
        Throwing.Supplier<ApngEncoderOptions.Builder> full = () -> ApngEncoderOptions.builder().compressionLevel(4)
                .filter(PngEncoderOptions.Filter.SUB).loopCount(3).colorProfile(ColorProfile.srgb())
                .exif(new byte[]{1}).xmp(new byte[]{2, 3});
        ValueContract.check(() -> full.get().build(), List.of(
                full.get().compressionLevel(7).build(),
                full.get().filter(PngEncoderOptions.Filter.NONE).build(),
                full.get().loopCount(0).build(),
                full.get().colorProfile(ColorProfile.adobeRgb()).build(),
                full.get().noColorProfile().build(),
                full.get().exif(new byte[]{9}).build(),
                full.get().noExif().build(),
                full.get().xmp(new byte[]{2, 4}).build(),
                full.get().noXmp().build()));
        assertEquals(full.get().build(), full.get().build().toBuilder().build());
        var text = full.get().build().toString();
        for (var part : List.of("compressionLevel=4", "filter=SUB", "loopCount=3", "exif=1 bytes", "xmp=2 bytes")) {
            assertTrue(text.contains(part), text + " names " + part);
        }
    }
}

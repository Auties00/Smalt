package com.github.auties00.smalt.property;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.color.ColorTransform;
import com.github.auties00.smalt.io.MediaSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A color profile whose curves are damaged is {@link MediaException.Malformed} where the encoder has to read it, in lossy
 * JPEG XL, and is embedded as it is or left out elsewhere, as {@link ImageEncoderOptions#colorProfile()} documents.
 */
@DisplayName("a damaged color profile")
class DamagedColorProfileTest {
    static Stream<ImageFormat> formats() {
        return Arrays.stream(ImageFormat.values()).filter(Images::isEncodable);
    }

    static Stream<ImageFormat> animated() {
        return Arrays.stream(ImageFormat.values()).filter(Images::isAnimationEncodable);
    }

    private static ColorProfile damaged() throws Exception {
        var data = ColorProfile.displayP3().toByteArray();
        var tags = data[131] & 0xFF;
        for (var tag = 0; tag < tags; tag++) {
            var entry = 132 + 12 * tag;
            if (data[entry + 1] == 'T' && data[entry + 2] == 'R' && data[entry + 3] == 'C') {
                var offset = (data[entry + 5] & 0xFF) << 16 | (data[entry + 6] & 0xFF) << 8 | data[entry + 7] & 0xFF;
                data[offset] = 'x';
            }
        }
        var profile = ColorProfile.parse(data);
        assertThrows(MediaException.Malformed.class, () -> ColorTransform.create(profile, ColorProfile.srgb()));
        return profile;
    }

    private static RgbaPicture picture() {
        var picture = RgbaPicture.allocate(24, 16, false);
        for (var index = 0; index < picture.pixels().length; index++) {
            picture.pixels()[index] = (byte) (index % 4 == 3 ? 255 : index * 7);
        }
        return picture;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("formats")
    @DisplayName("is Malformed or leaves the pixels as they are")
    void encode(ImageFormat format) throws Exception {
        var options = ImageEncoderOptions.builder().colorProfile(damaged()).build();
        if (format == ImageFormat.JXL) {
            assertThrows(MediaException.Malformed.class, () -> Images.encode(picture(), format, options));
            assertThrows(MediaException.Malformed.class, () -> Images.encode(picture(), format, options,
                    MediaSink.of(new ByteArrayOutputStream())));
            var lossless = options.toBuilder().lossless(true).build();
            assertTrue(Images.encode(picture(), format, lossless).length > 0);
            return;
        }
        var bytes = Images.encode(picture(), format, options);
        if (Images.decode(bytes).colorProfile().isEmpty()) {
            assertArrayEquals(Images.encode(picture(), format, ImageEncoderOptions.defaults()), bytes);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("animated")
    @DisplayName("is Malformed or embedded in an animation")
    void animation(ImageFormat format) throws Exception {
        var options = ImageEncoderOptions.builder().colorProfile(damaged()).build();
        var out = new ByteArrayOutputStream();
        try (var writer = Images.openAnimationWriter(format, 24, 16, options, MediaSink.of(out))) {
            if (format == ImageFormat.JXL) {
                assertThrows(MediaException.Malformed.class, () -> writer.write(picture(), 100_000));
                return;
            }
            writer.write(picture(), 100_000);
            writer.finish();
        }
        assertTrue(out.size() > 0);
    }
}

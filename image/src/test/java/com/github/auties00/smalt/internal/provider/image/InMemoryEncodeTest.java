package com.github.auties00.smalt.internal.provider.image;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.bmp.BmpEncoder;
import com.github.auties00.smalt.image.bmp.BmpEncoderOptions;
import com.github.auties00.smalt.image.ico.IcoEncoder;
import com.github.auties00.smalt.image.ico.IcoEncoderOptions;
import com.github.auties00.smalt.image.ico.IcoEntry;
import com.github.auties00.smalt.io.MediaSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Covers the {@code byte[]} forms of the encoders that write as they encode (BMP, ICO and cursors): each call goes
 * through a helper whose {@code throws} clause names only {@link MediaException}, which proves at compile time that
 * they declare neither {@link java.io.IOException} nor {@link InterruptedException}, and each result equals the bytes
 * the sink form writes.
 */
@DisplayName("encoders to byte[]")
class InMemoryEncodeTest {
    private static RgbaPicture picture(int width, int height, int seed) {
        var random = new Random(seed);
        var picture = RgbaPicture.allocate(width, height, true);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i % 4 == 3 ? 255 - (i / 4) % 5 : random.nextInt(256));
        }
        return picture;
    }

    private static byte[] bmp(Picture picture, BmpEncoderOptions options) throws MediaException, InterruptedException {
        return BmpEncoder.encode(picture, options);
    }

    private static byte[] bmp(Picture picture) throws MediaException, InterruptedException {
        return BmpEncoder.encode(picture);
    }

    private static byte[] ico(Picture picture, IcoEncoderOptions options) throws MediaException, InterruptedException {
        return IcoEncoder.encode(picture, options);
    }

    private static byte[] ico(Picture picture) throws MediaException, InterruptedException {
        return IcoEncoder.encode(picture);
    }

    private static byte[] ico(List<? extends Picture> pictures, IcoEncoderOptions options) throws MediaException, InterruptedException {
        return IcoEncoder.encode(pictures, options);
    }

    private static byte[] cursor(List<? extends Picture> pictures, List<IcoEntry.Hotspot> hotspots)
            throws MediaException, InterruptedException {
        return IcoEncoder.encodeCursor(pictures, hotspots, IcoEncoderOptions.defaults());
    }

    @Test
    @DisplayName("BmpEncoder.encode to byte[] writes what the sink form writes")
    void bmp() throws Exception {
        var picture = picture(37, 19, 1);
        for (var options : List.of(BmpEncoderOptions.defaults(), BmpEncoderOptions.builder().runLength(true).build(),
                BmpEncoderOptions.builder().topDown(true).build())) {
            var sink = MediaSink.memory();
            BmpEncoder.encode(picture, options, sink);
            assertArrayEquals(sink.toByteArray(), bmp(picture, options), options.toString());
        }
        var sink = MediaSink.memory();
        BmpEncoder.encode(picture, BmpEncoderOptions.defaults(), sink);
        assertArrayEquals(sink.toByteArray(), bmp(picture));
    }

    @Test
    @DisplayName("IcoEncoder.encode and encodeCursor to byte[] write what the sink forms write")
    void ico() throws Exception {
        var large = picture(64, 64, 2);
        var options = IcoEncoderOptions.builder().sizes(16, 32, 48).build();
        var sink = MediaSink.memory();
        IcoEncoder.encode(large, options, sink);
        assertArrayEquals(sink.toByteArray(), ico(large, options));
        sink = MediaSink.memory();
        IcoEncoder.encode(large, IcoEncoderOptions.defaults(), sink);
        assertArrayEquals(sink.toByteArray(), ico(large));

        var pictures = List.of(picture(16, 16, 3), picture(32, 32, 4));
        sink = MediaSink.memory();
        IcoEncoder.encode(pictures, IcoEncoderOptions.defaults(), sink);
        assertArrayEquals(sink.toByteArray(), ico(pictures, IcoEncoderOptions.defaults()));

        var hotspots = List.of(new IcoEntry.Hotspot(1, 2), new IcoEntry.Hotspot(5, 7));
        sink = MediaSink.memory();
        IcoEncoder.encodeCursor(pictures, hotspots, IcoEncoderOptions.defaults(), sink);
        assertArrayEquals(sink.toByteArray(), cursor(pictures, hotspots));
    }
}

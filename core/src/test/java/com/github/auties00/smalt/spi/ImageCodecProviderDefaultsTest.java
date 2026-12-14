package com.github.auties00.smalt.spi;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the defaults of the two forms of {@link ImageCodecProvider#probe} and {@link ImageCodecProvider#decode}: a
 * provider that implements only the forms over a {@link MemoryMediaSource} serves every {@link MediaSource}, which
 * the defaults read whole within the limits; a provider that implements neither refuses both.
 */
class ImageCodecProviderDefaultsTest {
    /**
     * A provider of the memory forms only, recording the source each call receives.
     */
    private static final class MemoryOnly implements ImageCodecProvider {
        MemoryMediaSource probed;
        MemoryMediaSource decoded;

        @Override
        public boolean decodes(ImageFormat format) {
            return format == ImageFormat.BMP;
        }

        @Override
        public ImageInfo probe(MemoryMediaSource source) {
            probed = source;
            return new ImageInfo(ImageFormat.BMP, 1, 1, false, false, 1, Orientation.NORMAL);
        }

        @Override
        public DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options) {
            decoded = source;
            return new DecodedImage(RgbaPicture.allocate(1, 1, false), ImageFormat.BMP, Orientation.NORMAL, 1, 1,
                    Optional.empty(), Optional.empty());
        }
    }

    /**
     * A source that is not in memory, over an array, which may hide its size.
     */
    private record Streamed(byte[] data, boolean sized) implements MediaSource {
        @Override
        public long size() {
            return sized ? data.length : -1;
        }

        @Override
        public int read(long position, byte[] buffer, int offset, int length) {
            if (position >= data.length) {
                return length == 0 ? 0 : -1;
            }
            var count = (int) Math.min(length, Math.min(3, data.length - position));
            System.arraycopy(data, (int) position, buffer, offset, count);
            return count;
        }

        @Override
        public void close() {
        }
    }

    private static byte[] bytes(MemoryMediaSource source) {
        var data = new byte[(int) source.size()];
        source.read(0, data, 0, data.length);
        return data;
    }

    private static final byte[] DATA = "BM a small input of a fake format".getBytes();

    @Test
    @DisplayName("a source in memory reaches the memory forms as it is")
    void memorySourcePassesThrough() throws Exception {
        var provider = new MemoryOnly();
        MediaSource source = MediaSource.of(DATA);
        provider.probe(source);
        provider.decode(source, ImageDecoderOptions.defaults());
        assertSame(source, provider.probed);
        assertSame(source, provider.decoded);
    }

    @Test
    @DisplayName("any other source is read whole, sized or not, and its bytes reach the memory forms")
    void otherSourcesAreReadWhole() throws Exception {
        for (var sized : new boolean[]{true, false}) {
            var provider = new MemoryOnly();
            provider.probe(new Streamed(DATA, sized));
            provider.decode(new Streamed(DATA, sized), ImageDecoderOptions.defaults());
            assertArrayEquals(DATA, bytes(provider.probed));
            assertArrayEquals(DATA, bytes(provider.decoded));
        }
    }

    @Test
    @DisplayName("the decode default reads within the limits of the options")
    void decodeHonorsLimits() {
        var provider = new MemoryOnly();
        var options = ImageDecoderOptions.builder()
                .limits(MediaLimits.builder().maxBytes(DATA.length - 1).build())
                .build();
        var failure = assertThrows(MediaException.LimitExceeded.class,
                () -> provider.decode(new Streamed(DATA, true), options));
        assertEquals(MediaException.LimitExceeded.Limit.BYTES, failure.limit());
        assertEquals(null, provider.decoded);
    }

    @Test
    @DisplayName("a provider that decodes no format refuses both forms")
    void noFormat() {
        var provider = new ImageCodecProvider() {
        };
        var memory = MediaSource.of(Arrays.copyOf(DATA, DATA.length));
        assertThrows(UnsupportedOperationException.class, () -> provider.probe(memory));
        assertThrows(UnsupportedOperationException.class,
                () -> provider.decode(memory, ImageDecoderOptions.defaults()));
        assertThrows(UnsupportedOperationException.class, () -> provider.probe(new Streamed(DATA, true)));
        assertThrows(UnsupportedOperationException.class,
                () -> provider.decode(new Streamed(DATA, true), ImageDecoderOptions.defaults()));
        var picture = RgbaPicture.allocate(1, 1, true);
        assertThrows(UnsupportedOperationException.class,
                () -> provider.encode(picture, ImageFormat.PNG, ImageEncoderOptions.defaults()));
        assertThrows(UnsupportedOperationException.class,
                () -> provider.encode(picture, ImageFormat.PNG, ImageEncoderOptions.defaults(), MediaSink.memory()));
    }

    @Test
    @DisplayName("the sink form of encode writes the bytes of the in-memory form")
    void encodeToSink() throws Exception {
        var provider = new ImageCodecProvider() {
            @Override
            public byte[] encode(Picture picture, ImageFormat format, ImageEncoderOptions options) {
                return new byte[]{1, 2, 3, (byte) picture.width()};
            }
        };
        var sink = MediaSink.memory();
        sink.write(new byte[]{9});
        provider.encode(RgbaPicture.allocate(7, 1, true), ImageFormat.PNG, ImageEncoderOptions.defaults(), sink);
        assertArrayEquals(new byte[]{9, 1, 2, 3, 7}, sink.toByteArray());
        assertThrows(NullPointerException.class, () -> provider.encode(RgbaPicture.allocate(1, 1, true),
                ImageFormat.PNG, ImageEncoderOptions.defaults(), null));
    }
}

package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gainmap.GainMapChannel;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the in-memory entry points of HEIC: the {@code byte[]} methods of {@link Images} and the
 * {@link MemoryMediaSource} overloads of {@link HeicDecoder}, for a still image and for an image sequence, and its
 * gain map, auxiliary image and stereo view overloads. Each call
 * goes through a helper whose {@code throws} clause names only {@link MediaException} (or nothing), which proves at
 * compile time that the in-memory path declares neither {@link java.io.IOException} nor
 * {@link InterruptedException}; each result is compared with the one of the {@link MediaSource} path, and an input
 * cut short is {@link MediaException.Malformed}.
 */
@DisplayName("HEIC in memory")
class HeicInMemoryTest {
    private static RgbaPicture picture(int seed) {
        var random = new Random(seed);
        var picture = RgbaPicture.allocate(40, 24, true);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i % 4 == 3 ? 255 - (i / 4) % 7 : (i / 4 % 40) * 5 + random.nextInt(24));
        }
        return picture;
    }

    private static byte[] still() throws Exception {
        return Images.encode(picture(42), ImageFormat.HEIC);
    }

    private static byte[] sequence() throws Exception {
        var sink = MediaSink.memory();
        try (var writer = Images.openAnimationWriter(ImageFormat.HEIC, 40, 24, ImageEncoderOptions.defaults(), sink)) {
            writer.write(picture(1), 100_000);
            writer.write(picture(2), 100_000);
            writer.finish();
        }
        return sink.toByteArray();
    }

    /**
     * Returns a copy of a file whose top-level {@code meta} box is a {@code free} box, so that the file shows its
     * image sequence, which the demuxer of the movie reads.
     */
    private static byte[] sequenceOnly(byte[] file) {
        var copy = file.clone();
        var buffer = ByteBuffer.wrap(copy);
        for (var at = 0; at + 8 <= copy.length; at += buffer.getInt(at)) {
            if (buffer.getInt(at + 4) == 0x6D657461) {
                buffer.putInt(at + 4, 0x66726565);
                return copy;
            }
        }
        throw new AssertionError("no meta box");
    }

    private static Optional<ImageFormat> detectInMemory(byte[] data) {
        return Images.detect(data);
    }

    private static ImageInfo probeInMemory(byte[] data) throws MediaException, InterruptedException {
        return Images.probe(data);
    }

    private static DecodedImage decodeInMemory(byte[] data) throws MediaException, InterruptedException {
        return Images.decode(data);
    }

    private static DecodedImage decodeInMemory(byte[] data, ImageDecoderOptions options) throws MediaException, InterruptedException {
        return Images.decode(data, options);
    }

    private static ImageInfo probeWithDecoder(MemoryMediaSource source) throws MediaException, InterruptedException {
        return HeicDecoder.probe(source);
    }

    private static DecodedImage decodeWithDecoder(MemoryMediaSource source) throws MediaException, InterruptedException {
        return HeicDecoder.decode(source);
    }

    private static DecodedImage decodeWithDecoder(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        return HeicDecoder.decode(source, options);
    }

    private static Optional<GainMap> gainMapInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
        return HeicDecoder.decodeGainMap(source);
    }

    private static Optional<GainMap> gainMapInMemory(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        return HeicDecoder.decodeGainMap(source, options);
    }

    private static List<AuxiliaryImage> auxiliariesInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
        return HeicDecoder.auxiliaryImages(source);
    }

    private static List<AuxiliaryImage> auxiliariesInMemory(MemoryMediaSource source, MediaLimits limits)
            throws MediaException, InterruptedException {
        return HeicDecoder.auxiliaryImages(source, limits);
    }

    private static DecodedImage auxiliaryInMemory(MemoryMediaSource source, int index) throws MediaException, InterruptedException {
        return HeicDecoder.decodeAuxiliaryImage(source, index);
    }

    private static DecodedImage auxiliaryInMemory(MemoryMediaSource source, int index, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        return HeicDecoder.decodeAuxiliaryImage(source, index, options);
    }

    private static Optional<DecodedImage> stereoInMemory(MemoryMediaSource source, int view) throws MediaException, InterruptedException {
        return HeicDecoder.decodeStereoView(source, view);
    }

    private static Optional<DecodedImage> stereoInMemory(MemoryMediaSource source, int view,
                                                         ImageDecoderOptions options) throws MediaException, InterruptedException {
        return HeicDecoder.decodeStereoView(source, view, options);
    }

    private static byte[] withGainMap() throws Exception {
        var metadata = GainMapMetadata.of(0, 2.0, new GainMapChannel(0, 2.0, 1, 1.0 / 64, 1.0 / 64));
        return HeicEncoder.encode(picture(7), new GainMap(metadata, picture(8)));
    }

    private static void assertSameGainMap(GainMap expected, GainMap actual) throws MediaException {
        assertEquals(expected.metadata(), actual.metadata());
        assertEquals(expected.alternateProfile(), actual.alternateProfile());
        assertEquals(expected.alternateLightLevel(), actual.alternateLightLevel());
        var width = expected.image().width();
        assertEquals(width, actual.image().width());
        RasterTesting.assertSameRgba(RasterTesting.tight(ImageOps.toRgba(expected.image())),
                RasterTesting.tight(ImageOps.toRgba(actual.image())), width, "gain map pixels");
    }

    /**
     * A call of either path.
     */
    private interface Call {
        Object get() throws Exception;
    }

    /**
     * Asserts that the memory call returns what the source call returns, or fails as it does, an exact read past the
     * end of the source ({@link EOFException}) being {@link MediaException.Malformed} in memory.
     */
    private static void assertSameOutcome(Call overSource, Call inMemory, int length) {
        Object expected;
        try {
            expected = overSource.get();
        } catch (EOFException exception) {
            assertThrows(MediaException.Malformed.class, inMemory::get, "length " + length);
            return;
        } catch (Exception exception) {
            assertThrows(exception.getClass(), inMemory::get, "length " + length);
            return;
        }
        try {
            assertEquals(expected, inMemory.get(), "length " + length);
        } catch (Exception exception) {
            throw new AssertionError("length " + length + ": the memory path failed where the source path did not",
                    exception);
        }
    }

    private static void assertSameImage(DecodedImage expected, DecodedImage actual) throws MediaException {
        assertEquals(expected.format(), actual.format());
        assertEquals(expected.orientation(), actual.orientation());
        assertEquals(expected.sourceWidth(), actual.sourceWidth());
        assertEquals(expected.sourceHeight(), actual.sourceHeight());
        assertEquals(expected.colorProfile(), actual.colorProfile());
        assertEquals(expected.picture().getClass(), actual.picture().getClass());
        var width = expected.picture().width();
        assertEquals(width, actual.picture().width());
        assertEquals(expected.picture().height(), actual.picture().height());
        RasterTesting.assertSameRgba(RasterTesting.tight(ImageOps.toRgba(expected.picture())),
                RasterTesting.tight(ImageOps.toRgba(actual.picture())), width, "pixels");
    }

    @Test
    @DisplayName("detect, probe and decode of byte[] equal those of a MediaSource")
    void registry() throws Exception {
        var data = still();
        var copy = data.clone();
        assertEquals(Optional.of(ImageFormat.HEIC), detectInMemory(data));
        var info = probeInMemory(data);
        assertEquals(Images.probe(MediaSource.of(data)), info);
        assertEquals(40, info.width());
        assertEquals(24, info.height());
        assertSameImage(Images.decode(MediaSource.of(data)), decodeInMemory(data));
        var options = ImageDecoderOptions.builder().region(new Region(3, 5, 17, 9)).build();
        var region = decodeInMemory(data, options);
        assertEquals(17, region.picture().width());
        assertEquals(9, region.picture().height());
        assertSameImage(Images.decode(MediaSource.of(data), options), region);
        assertArrayEquals(copy, data, "the input is not modified");
    }

    @Test
    @DisplayName("the decoder's MemoryMediaSource overloads equal its MediaSource methods for arrays, buffers and segments")
    void decoder() throws Exception {
        var data = still();
        MediaSource plain = MediaSource.of(data);
        assertEquals(HeicDecoder.probe(plain), probeWithDecoder(MediaSource.of(data)));
        var expected = HeicDecoder.decode(plain);
        assertSameImage(expected, decodeWithDecoder(MediaSource.of(data)));
        var padded = new byte[data.length + 7];
        System.arraycopy(data, 0, padded, 5, data.length);
        assertSameImage(expected, decodeWithDecoder(MediaSource.of(padded, 5, data.length)));
        assertSameImage(expected, decodeWithDecoder(MediaSource.of(ByteBuffer.wrap(data))));
        try (var arena = Arena.ofShared()) {
            var segment = arena.allocate(data.length);
            segment.copyFrom(MemorySegment.ofArray(data));
            assertSameImage(expected, decodeWithDecoder(MediaSource.of(segment)));
        }
        var options = ImageDecoderOptions.builder().region(new Region(1, 2, 8, 6)).build();
        assertSameImage(HeicDecoder.decode(plain, options), decodeWithDecoder(MediaSource.of(data), options));
    }

    @Test
    @DisplayName("an image sequence in memory probes and decodes as through a MediaSource")
    void imageSequence() throws Exception {
        var data = sequence();
        assertEquals(Optional.of(ImageFormat.HEIC), detectInMemory(data));
        MediaSource plain = MediaSource.of(data);
        assertEquals(HeicDecoder.probe(plain), probeWithDecoder(MediaSource.of(data)));
        assertEquals(Images.probe(plain), probeInMemory(data));
        assertSameImage(HeicDecoder.decode(plain), decodeWithDecoder(MediaSource.of(data)));
        assertSameImage(Images.decode(plain), decodeInMemory(data));

        var movie = sequenceOnly(data);
        MediaSource movieSource = MediaSource.of(movie);
        var info = probeWithDecoder(MediaSource.of(movie));
        assertEquals(2, info.frameCount());
        assertEquals(HeicDecoder.probe(movieSource), info);
        assertEquals(Images.probe(movieSource), probeInMemory(movie));
        assertSameImage(HeicDecoder.decode(movieSource), decodeWithDecoder(MediaSource.of(movie)));
        assertSameImage(Images.decode(movieSource), decodeInMemory(movie));
        // a movie cut short fails in memory as through a MediaSource, with Malformed for an exact read past the end
        for (var length : new int[]{movie.length / 3, movie.length / 2, movie.length - 1}) {
            var cut = Arrays.copyOf(movie, length);
            Class<? extends MediaException> expected;
            try {
                Images.decode((MediaSource) MediaSource.of(cut));
                expected = null;
            } catch (EOFException exception) {
                expected = MediaException.Malformed.class;
            } catch (MediaException exception) {
                expected = exception.getClass();
            }
            if (expected == null) {
                assertDoesNotThrow(() -> decodeInMemory(cut), "length " + length);
            } else {
                assertThrows(expected, () -> decodeInMemory(cut), "length " + length);
            }
        }
    }

    @Test
    @DisplayName("an input cut short is Malformed")
    void truncated() throws Exception {
        var data = still();
        for (var length : new int[]{24, data.length / 2, data.length - 1}) {
            var cut = Arrays.copyOf(data, length);
            assertEquals(Images.detect(MediaSource.of(cut)), detectInMemory(cut), "length " + length);
            assertThrows(MediaException.Malformed.class, () -> decodeInMemory(cut), "length " + length);
            assertThrows(MediaException.Malformed.class, () -> decodeWithDecoder(MediaSource.of(data, 0, length)),
                    "length " + length);
        }
    }

    @Test
    @DisplayName("the gain map and auxiliary image overloads of a file in memory equal the MediaSource methods")
    void gainMapAndAuxiliaries() throws Exception {
        var data = withGainMap();
        MediaSource plain = MediaSource.of(data);
        assertSameGainMap(HeicDecoder.decodeGainMap(plain).orElseThrow(),
                gainMapInMemory(MediaSource.of(data)).orElseThrow());
        var deep = ImageDecoderOptions.builder().highBitDepth(true).build();
        assertSameGainMap(HeicDecoder.decodeGainMap(plain, deep).orElseThrow(),
                gainMapInMemory(MediaSource.of(data), deep).orElseThrow());
        var listed = auxiliariesInMemory(MediaSource.of(data));
        assertEquals(HeicDecoder.auxiliaryImages(plain), listed);
        assertEquals(HeicDecoder.auxiliaryImages(plain, MediaLimits.DEFAULT),
                auxiliariesInMemory(MediaSource.of(data), MediaLimits.DEFAULT));
        assertTrue(listed.size() >= 2, "the alpha plane and the gain map are listed: " + listed);
        for (var index = 0; index < listed.size(); index++) {
            assertSameImage(HeicDecoder.decodeAuxiliaryImage(plain, index),
                    auxiliaryInMemory(MediaSource.of(data), index));
            assertSameImage(HeicDecoder.decodeAuxiliaryImage(plain, index, deep),
                    auxiliaryInMemory(MediaSource.of(data), index, deep));
        }
        var size = listed.size();
        assertThrows(IndexOutOfBoundsException.class, () -> auxiliaryInMemory(MediaSource.of(data), size));
        assertTrue(gainMapInMemory(MediaSource.of(still())).isEmpty());
        // a file cut short fails in memory as through a MediaSource, with Malformed for an exact read past the end
        for (var length : new int[]{24, data.length / 2, data.length - 1}) {
            var cut = Arrays.copyOf(data, length);
            assertSameOutcome(() -> HeicDecoder.decodeGainMap((MediaSource) MediaSource.of(cut)).isPresent(),
                    () -> gainMapInMemory(MediaSource.of(cut)).isPresent(), length);
            assertSameOutcome(() -> HeicDecoder.auxiliaryImages((MediaSource) MediaSource.of(cut)),
                    () -> auxiliariesInMemory(MediaSource.of(cut)), length);
            assertSameOutcome(
                    () -> HeicDecoder.decodeAuxiliaryImage((MediaSource) MediaSource.of(cut), 0).picture().width(),
                    () -> auxiliaryInMemory(MediaSource.of(cut), 0).picture().width(), length);
        }
        assertThrows(MediaException.Malformed.class, () -> auxiliariesInMemory(MediaSource.of(data, 0, 24)));
    }

    @Test
    @DisplayName("decodeStereoView of a file in memory equals the MediaSource method")
    void stereoView() throws Exception {
        var data = HeicVectors.read(HeicVectors.nokia("multilayer005.heic"));
        MediaSource plain = MediaSource.of(data);
        for (var view = 0; view < 2; view++) {
            assertSameImage(HeicDecoder.decodeStereoView(plain, view).orElseThrow(),
                    stereoInMemory(MediaSource.of(data), view).orElseThrow());
            var options = ImageDecoderOptions.builder().region(new Region(0, 0, 16, 8)).build();
            assertSameImage(HeicDecoder.decodeStereoView(plain, view, options).orElseThrow(),
                    stereoInMemory(MediaSource.of(data), view, options).orElseThrow());
        }
        assertTrue(stereoInMemory(MediaSource.of(still()), 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> stereoInMemory(MediaSource.of(data), 2));
        assertThrows(MediaException.Malformed.class,
                () -> stereoInMemory(MediaSource.of(data, 0, data.length / 2), 0));
    }
}

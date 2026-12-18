package com.github.auties00.smalt.property;

import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.avif.AvifEncoder;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
import com.github.auties00.smalt.image.gif.GifAnimationEncoder;
import com.github.auties00.smalt.image.gif.GifEncoder;
import com.github.auties00.smalt.image.gif.GifEncoderOptions;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.image.jpeg.JpegEncoder;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.image.jxl.JxlAnimationEncoder;
import com.github.auties00.smalt.image.jxl.JxlEncoder;
import com.github.auties00.smalt.image.jxl.JxlEncoderOptions;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.QuantizeMethod;
import com.github.auties00.smalt.image.png.ApngEncoder;
import com.github.auties00.smalt.image.png.PngEncoder;
import com.github.auties00.smalt.image.png.PngEncoderOptions;
import com.github.auties00.smalt.image.tiff.TiffCompression;
import com.github.auties00.smalt.image.tiff.TiffEncoder;
import com.github.auties00.smalt.image.tiff.TiffEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpAnimationEncoder;
import com.github.auties00.smalt.image.webp.WebpAnimationEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpEncoder;
import com.github.auties00.smalt.image.webp.WebpEncoderOptions;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the still image, animation and page encoders to the interrupt contract: a call checks the interrupt status at
 * every unit of work, throws {@link InterruptedException} with the status clear, and had no effect, so the same call
 * made again gives the file of an uninterrupted run, and a frame dropped instead gives the file without that frame.
 */
@DisplayName("interrupt contract of the image encoders")
class ImageEncoderInterruptContractTest {
    private static final int WIDTH = 480;
    private static final int HEIGHT = 360;
    private static final int FRAMES = 5;

    /**
     * The interrupt points tried per case.
     */
    private static final int POINTS = 6;

    /**
     * An encoder run.
     */
    interface Scenario {
        byte[] run(Calls calls) throws Exception;
    }

    /**
     * A named encoder run.
     *
     * @param name the name
     * @param droppable whether frames can be left out
     * @param scenario the run
     */
    record Case(String name, boolean droppable, Scenario scenario) {
        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * Makes the calls of a run, each again when an interrupt ended it, or leaves an interrupted frame out.
     */
    static final class Calls {
        private final boolean drop;
        private final int omitted;
        private final TimedInterrupts timed;
        private int next;
        private int dropped = -1;
        private int interrupted;

        Calls(boolean drop, int omitted) {
            this.drop = drop;
            this.omitted = omitted;
            this.timed = null;
        }

        /**
         * Constructs the calls of a run another thread interrupts.
         */
        Calls(TimedInterrupts timed) {
            this.drop = false;
            this.omitted = -1;
            this.timed = timed;
        }

        <T> T call(Throwing.Supplier<T> call) throws Exception {
            if (timed != null) {
                return timed.call(call);
            }
            while (true) {
                try {
                    return call.get();
                } catch (InterruptedException exception) {
                    interrupted++;
                    assertFalse(Thread.currentThread().isInterrupted(), "the status is clear");
                }
            }
        }

        void frame(Throwing.Runnable call) throws Exception {
            if (timed != null) {
                timed.call(() -> {
                    call.run();
                    return null;
                });
                return;
            }
            var index = next++;
            if (index == omitted) {
                return;
            }
            while (true) {
                try {
                    call.run();
                    return;
                } catch (InterruptedException exception) {
                    interrupted++;
                    assertFalse(Thread.currentThread().isInterrupted(), "the status is clear");
                    if (drop && dropped < 0 && index > 0) {
                        dropped = index;
                        return;
                    }
                }
            }
        }
    }

    private static RgbaPicture flat(int width, int height, int frame, boolean alpha) {
        var picture = RgbaPicture.allocate(width, height, alpha);
        var colors = new int[]{0xFF30A0F0, 0xFFFFFFFF, 0xFF202020, 0xFF40C040, 0xFFE0E020};
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var glyph = (x % 24 < 10 && y % 20 < 12) && ((x % 24 * 7 + y % 20 * 5) % 11 < 6);
                var color = glyph ? colors[2] : colors[1];
                var bx = x - 20 - frame * 30;
                var by = y - 40 - frame * 12;
                if (bx >= 0 && by >= 0 && bx < 120 && by < 90) {
                    color = colors[(frame + bx / 40) % colors.length];
                }
                if (alpha && (x + y + frame * 9) % 97 < 30) {
                    color = 0;
                }
                var at = y * picture.stride() + x * 4;
                for (var channel = 0; channel < 4; channel++) {
                    picture.pixels()[at + channel] = (byte) (color >>> channel * 8);
                }
            }
        }
        return picture;
    }

    private static RgbaPicture photo(int frame, boolean alpha) {
        try {
            var picture = ImageOps.toRgba(Streams.picture(WIDTH, HEIGHT, frame, 11));
            if (!alpha) {
                return picture;
            }
            var out = RgbaPicture.allocate(WIDTH, HEIGHT, true);
            for (var y = 0; y < HEIGHT; y++) {
                System.arraycopy(picture.pixels(), y * picture.stride(), out.pixels(), y * out.stride(), WIDTH * 4);
                for (var x = 0; x < WIDTH; x++) {
                    out.pixels()[y * out.stride() + x * 4 + 3] = (byte) Math.min(255, x + y / 2 + frame * 4);
                }
            }
            return out;
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private static Rgba16Picture deep(int frame) {
        var source = photo(frame, true);
        var out = Rgba16Picture.allocate(WIDTH, HEIGHT, true);
        for (var y = 0; y < HEIGHT; y++) {
            for (var i = 0; i < WIDTH * 4; i++) {
                var value = source.pixels()[y * source.stride() + i] & 0xFF;
                out.pixels()[y * out.stride() + i] = (short) (value * 257 ^ (i * 31 & 0x3F));
            }
        }
        return out;
    }

    private static Case still(String name, Throwing.Supplier<byte[]> encode) {
        return new Case(name, false, calls -> calls.call(encode));
    }

    /**
     * Opens a writer on a sink.
     */
    private interface Opener<T> {
        T open(MediaSink sink) throws Exception;
    }

    private static Case animation(String name, List<RgbaPicture> frames, Opener<AnimationWriter> opener) {
        return new Case(name, true, calls -> {
            var bytes = MediaSink.memory();
            try (var writer = opener.open(bytes)) {
                for (var frame : frames) {
                    calls.frame(() -> writer.write(frame, 40_000));
                }
                calls.call(() -> {
                    writer.finish();
                    return null;
                });
            }
            return bytes.toByteArray();
        });
    }

    private static Case pages(String name, List<RgbaPicture> pictures, Opener<PageWriter> opener) {
        return new Case(name, true, calls -> {
            var bytes = MediaSink.memory();
            try (var writer = opener.open(bytes)) {
                for (var picture : pictures) {
                    calls.frame(() -> writer.write(picture));
                }
                calls.call(() -> {
                    writer.finish();
                    return null;
                });
            }
            return bytes.toByteArray();
        });
    }

    static List<Case> cases() throws Exception {
        var cases = new ArrayList<Case>();
        var photo = photo(0, false);
        var blended = photo(1, true);
        var yuv = Streams.picture(WIDTH, HEIGHT, 3, 11);
        var flat = flat(WIDTH, HEIGHT, 0, false);
        var holes = flat(WIDTH, HEIGHT, 1, true);
        var deep = deep(0);
        for (var format : ImageFormat.values()) {
            if (Images.isEncodable(format)) {
                var picture = format == ImageFormat.ICO ? flat(256, 256, 0, true) : yuv;
                cases.add(still(format + " defaults", () -> Images.encode(picture, format, ImageEncoderOptions.defaults())));
            }
        }
        for (var format : List.of(ImageFormat.PNG, ImageFormat.WEBP, ImageFormat.TIFF, ImageFormat.HEIC)) {
            cases.add(still(format + " lossless", () -> Images.encode(blended, format,
                    ImageEncoderOptions.builder().lossless(true).build())));
        }
        cases.add(still("JPEG progressive", () -> JpegEncoder.encode(photo,
                JpegEncoderOptions.builder().progressive(true).build())));
        cases.add(still("JPEG arithmetic", () -> JpegEncoder.encode(photo,
                JpegEncoderOptions.builder().arithmetic(true).build())));
        cases.add(still("JPEG optimized, restarts", () -> JpegEncoder.encode(photo,
                JpegEncoderOptions.builder().optimizeHuffman(true).restartInterval(16).build())));
        cases.add(still("JPEG lossless", () -> JpegEncoder.encode(photo,
                JpegEncoderOptions.builder().lossless(true).build())));
        cases.add(still("PNG palette", () -> PngEncoder.encode(flat, PngEncoderOptions.defaults())));
        cases.add(still("PNG 16 bits, interlaced, smallest", () -> PngEncoder.encode(deep,
                PngEncoderOptions.builder().interlaced(true).compressionLevel(9).build())));
        for (var method : QuantizeMethod.values()) {
            cases.add(still("GIF " + method, () -> GifEncoder.encode(photo,
                    GifEncoderOptions.builder().method(method).interlaced(true).build())));
        }
        cases.add(still("TIFF deflate tiles, overviews", () -> TiffEncoder.encode(photo, TiffEncoderOptions.builder()
                .compression(TiffCompression.DEFLATE).tiles(128, 128).overviews(2).build())));
        cases.add(still("TIFF LZW", () -> TiffEncoder.encode(photo, TiffEncoderOptions.builder()
                .compression(TiffCompression.LZW).build())));
        cases.add(still("WEBP lossless, flat", () -> WebpEncoder.encode(flat,
                WebpEncoderOptions.builder().lossless(true).method(6).quality(100).build())));
        cases.add(still("WEBP near lossless", () -> WebpEncoder.encode(photo,
                WebpEncoderOptions.builder().lossless(true).nearLossless(40).build())));
        cases.add(still("WEBP sharp, alpha, target size", () -> WebpEncoder.encode(blended,
                WebpEncoderOptions.builder().sharpYuv(true).method(5).targetSize(12_000).build())));
        for (var effort : new int[]{3, 7}) {
            cases.add(still("JXL lossless, effort " + effort, () -> JxlEncoder.encode(photo,
                    JxlEncoderOptions.builder().lossless(true).effort(effort).build())));
            cases.add(still("JXL lossy, effort " + effort, () -> JxlEncoder.encode(blended,
                    JxlEncoderOptions.builder().lossless(false).distance(1.5f).effort(effort).build())));
        }
        cases.add(still("JXL patches", () -> JxlEncoder.encode(flat,
                JxlEncoderOptions.builder().lossless(true).patches(true).build())));
        cases.add(still("JXL progressive modular", () -> JxlEncoder.encode(photo,
                JxlEncoderOptions.builder().lossless(false).distance(2).modular(true).progressive(true).build())));
        cases.add(still("AVIF grid, alpha", () -> AvifEncoder.encode(blended,
                AvifEncoderOptions.builder().speed(8).gridTileSize(256).build())));
        cases.add(still("HEIC grid, alpha", () -> HeicEncoder.encode(blended,
                HeicEncoderOptions.builder().gridTileSize(256).build())));

        var photos = new ArrayList<RgbaPicture>();
        var flats = new ArrayList<RgbaPicture>();
        var mixed = new ArrayList<RgbaPicture>();
        for (var i = 0; i < FRAMES; i++) {
            photos.add(photo(i, false));
            flats.add(flat(WIDTH, HEIGHT, i == 3 ? 2 : i, true));
            mixed.add(i == 2 ? photo(i, true) : flat(WIDTH, HEIGHT, i, false));
        }
        for (var format : List.of(ImageFormat.GIF, ImageFormat.PNG, ImageFormat.WEBP, ImageFormat.JXL, ImageFormat.AVIF,
                ImageFormat.HEIC)) {
            cases.add(animation(format + " animation", photos,
                    sink -> Images.openAnimationWriter(format, WIDTH, HEIGHT, sink)));
            if (format != ImageFormat.AVIF) {
                cases.add(animation(format + " animation, lossless", flats, sink -> Images.openAnimationWriter(format,
                        WIDTH, HEIGHT, ImageEncoderOptions.builder().lossless(true).build(), sink)));
            }
        }
        cases.add(animation("GIF animation, flat then photo", mixed, sink -> GifAnimationEncoder.openAnimationWriter(
                WIDTH, HEIGHT, GifEncoderOptions.defaults(), sink)));
        cases.add(animation("JXL animation, lossy", mixed, sink -> JxlAnimationEncoder.openAnimationWriter(WIDTH, HEIGHT,
                JxlEncoderOptions.builder().lossless(false).build(), sink)));
        cases.add(animation("AVIF animation, inter frames, alpha", mixed, sink -> AvifEncoder.openAnimationWriter(WIDTH,
                HEIGHT, AvifEncoderOptions.builder().speed(8).interFrames(true).build(), sink)));
        cases.add(animation("HEIC animation, inter frames, alpha", mixed, sink -> HeicEncoder.openAnimationWriter(WIDTH,
                HEIGHT, HeicEncoderOptions.builder().interFrames(true).build(), sink)));
        var webp = Map.of(
                "smallest", WebpAnimationEncoderOptions.builder().minimize(true).allowMixed(true).method(2).build(),
                "mixed", WebpAnimationEncoderOptions.builder().lossless(false).allowMixed(true).keyframes(1, 3).build(),
                "key frames", WebpAnimationEncoderOptions.builder().lossless(true).keyframes(2, 4).build());
        for (var name : List.of("smallest", "mixed", "key frames")) {
            cases.add(new Case("WEBP animation, " + name, true, calls -> {
                var encoder = new WebpAnimationEncoder(WIDTH, HEIGHT, webp.get(name));
                for (var frame : mixed) {
                    calls.frame(() -> encoder.addFrame(frame, 40));
                }
                return calls.call(encoder::finish);
            }));
        }
        cases.add(new Case("PNG animation, 16 bits, fallback", true, calls -> {
            var encoder = new ApngEncoder(WIDTH, HEIGHT);
            calls.frame(() -> encoder.setFallbackImage(photo));
            for (var i = 0; i < 3; i++) {
                var frame = deep(i);
                calls.frame(() -> encoder.addFrame(frame, Duration.ofMillis(40)));
            }
            return calls.call(encoder::finish);
        }));
        cases.add(pages("TIFF pages", photos, sink -> Images.openPageWriter(ImageFormat.TIFF, sink)));
        cases.add(pages("ICO pages", List.of(flat(256, 256, 0, true), flat(64, 64, 1, false), flat(32, 32, 0, true)),
                sink -> Images.openPageWriter(ImageFormat.ICO, sink)));
        cases.add(pages("AVIF pages", photos.subList(0, 2), sink -> AvifEncoder.openPageWriter(
                AvifEncoderOptions.builder().speed(9).build(), sink)));
        return cases;
    }

    @AfterEach
    void disarm() {
        ParallelBands.disarm();
        Thread.interrupted();
    }

    /**
     * Interrupts a case at sampled unit checks, and holds each run to the contract.
     *
     * @param input the case
     * @param points the interrupt points
     * @return the number of unit checks of an uninterrupted run
     */
    static int check(Case input, int points) throws Exception {
        ParallelBands.interruptAt(Integer.MAX_VALUE);
        byte[] expected;
        int checks;
        try {
            expected = input.scenario.run(new Calls(false, -1));
        } finally {
            checks = Integer.MAX_VALUE - ParallelBands.disarm();
        }
        // the helpers of the pool take most units of some encoders, and the calling thread counts its own only
        assertTrue(checks >= 1, input + " never checks the interrupt status");
        var count = Math.min(checks, points);
        var interrupted = 0;
        for (var index = 0; index < count; index++) {
            var point = 1 + (int) ((long) index * checks / count);
            var calls = new Calls(input.droppable && index % 3 == 2, -1);
            ParallelBands.interruptAt(point);
            byte[] actual;
            try {
                actual = input.scenario.run(calls);
            } finally {
                ParallelBands.disarm();
                Thread.interrupted();
            }
            interrupted += calls.interrupted;
            var wanted = calls.dropped < 0 ? expected : input.scenario.run(new Calls(false, calls.dropped));
            assertArrayEquals(wanted, actual, input + " interrupted at check " + point + " of " + checks
                    + (calls.dropped < 0 ? "" : ", frame " + calls.dropped + " dropped"));
        }
        assertTrue(interrupted > 0, input + " never threw at " + count + " of " + checks + " checks");
        return checks;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("a call answers the interrupt of another thread")
    void anotherThread(Case input) throws Exception {
        var calls = new TimedInterrupts(input + " encoder", 53, 12, false);
        var expected = input.scenario.run(new Calls(calls.measure()));
        for (var round = 0; round < 3; round++) {
            assertArrayEquals(expected, input.scenario.run(new Calls(calls.interrupt())), input.name);
        }
        calls.report();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("an interrupted call has no effect and gives the same file when it is made again")
    void interrupted(Case input) throws Exception {
        check(input, POINTS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("a call of an interrupted thread throws before it works")
    void interruptedBefore(Case input) throws Exception {
        Thread.currentThread().interrupt();
        var calls = new Calls(false, -1);
        input.scenario.run(calls);
        assertTrue(calls.interrupted > 0);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    @DisplayName("a write to the sink that an interrupt ends has no effect, and the TIFF file comes out the same")
    void brokenSink() throws Exception {
        var page = flat(64, 64, 0, false);
        var other = flat(64, 64, 200, false);
        var plain = new InterruptedSink();
        var reference = new TiffEncoder(TiffEncoderOptions.defaults(), plain);
        reference.addPage(page);
        reference.addPage(other);
        reference.finish();

        var sink = new InterruptedSink();
        var encoder = new TiffEncoder(TiffEncoderOptions.defaults(), sink);
        encoder.addPage(page);
        sink.interrupt = true;
        var interrupted = 0;
        try {
            encoder.addPage(other);
        } catch (InterruptedException expected) {
            interrupted++;
            sink.interrupt = false;
            encoder.addPage(other);
        }
        try {
            encoder.finish();
        } catch (InterruptedException expected) {
            interrupted++;
            sink.interrupt = false;
            encoder.finish();
        }
        assertEquals(1, interrupted, "the sink's interrupt ended exactly one call");
        assertArrayEquals(plain.bytes.toByteArray(), sink.bytes.toByteArray());
    }

    /**
     * A sink whose writes an interrupt ends on request.
     */
    private static final class InterruptedSink implements MediaSink {
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private boolean interrupt;
        private long position;

        @Override
        public void write(java.nio.ByteBuffer source) throws InterruptedException {
            if (interrupt) {
                throw new InterruptedException();
            }
            position += source.remaining();
            while (source.hasRemaining()) {
                bytes.write(source.get());
            }
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public void position(long position) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isSeekable() {
            return false;
        }

        @Override
        public void close() {
        }
    }
}

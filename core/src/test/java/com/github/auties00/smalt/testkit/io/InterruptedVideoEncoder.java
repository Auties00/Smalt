package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import org.opentest4j.AssertionFailedError;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;

/**
 * Checks the interrupt contract of a video encoder: a call that ends with {@link InterruptedException} had no effect.
 *
 * <p>The encoder is interrupted at the unit checks of the calling thread, one per run, and then used in the three ways
 * a caller may go on: the frame is given again, interrupted once more on the way, and the packets equal those of a run
 * without an interrupt; the frame is dropped, and the packets equal those of a run that never saw it; or the stream
 * ends there, with the packets of a stream of the frames before it. An interrupted {@link VideoEncoder#finish()} is
 * called again after the packets it left were polled. Before every frame and after the last the encoder may be adjusted
 * (bitrate, key frame requests) through a hook, which runs once for a frame whatever happens to it.
 */
public final class InterruptedVideoEncoder {
    /** What the test does after an interrupted call of {@link VideoEncoder#encode}. */
    private enum Then {
        RETRY, DROP, FINISH
    }

    /** A run: what the encoder produced, its unit checks, and the frame whose encode was interrupted, or -1. */
    private record Run(List<String> packets, int checks, int interrupts, int frame) {
    }

    /** Makes an encoder, the same one each time. */
    @FunctionalInterface
    public interface Factory {
        VideoEncoder create() throws Exception;
    }

    /** Adjusts the encoder before the frame of an index. */
    @FunctionalInterface
    public interface Hook {
        void before(VideoEncoder encoder, int frame) throws Exception;
    }

    /**
     * An encoder to interrupt.
     *
     * @param name what is encoded, for the failure messages
     * @param factory makes the encoder
     * @param frames the frames
     * @param threads the threads the encoder may use
     * @param hook adjusts the encoder before each frame and after the last
     */
    public record Case(String name, Factory factory, List<VideoFrame> frames, int threads, Hook hook) {
        public Case(String name, Factory factory, List<VideoFrame> frames) {
            this(name, factory, frames, 1, (_, _) -> {
            });
        }

        /**
         * Returns a number of unit checks that the calling thread exceeds in every run without an interrupt. With more
         * than one thread the helper threads may take every row, which leaves the calling thread only the checks at
         * the start of its calls: an encode and a poll for every frame, and the end.
         *
         * @param units the checks of each frame, when one thread does all the work
         * @return the bound
         */
        public int checksExceed(int units) {
            return (threads == 1 ? units : 2) * frames.size();
        }

        /** {@return the packets of a run without an interrupt, one line each} */
        public List<String> packets() throws Exception {
            return new InterruptedVideoEncoder(this).run(frames.size(), -1, 0, Then.RETRY).packets();
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * Returns frames whose timestamps are their indices: a textured scene that moves, with an object crossing it and a
     * little noise, and another scene from the frame {@code cut} on.
     *
     * @param width the width, even
     * @param height the height, even
     * @param count the number of frames
     * @param cut the first frame of the second scene, {@code count} for none; negative for {@link #screen}
     * @return the frames
     */
    public static List<VideoFrame> frames(int width, int height, int count, int cut) {
        if (cut < 0) {
            return screen(width, height, count);
        }
        var frames = new ArrayList<VideoFrame>();
        for (var index = 0; index < count; index++) {
            var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
            var random = new Random(index);
            var scene = index < cut ? 0 : 1;
            for (var row = 0; row < height; row++) {
                for (var column = 0; column < width; column++) {
                    var x = column + index * 3;
                    var y = row + index * 2;
                    var value = scene == 0 ? 50 + (x * 3 + y * 2 & 127) + ((x / 16 + y / 16 & 1) == 0 ? 20 : 0)
                            : 100 + (x / 8 * 37 ^ y / 8 * 59) % 90;
                    if (Math.abs(column - (index * 9 + width / 4) % width) < width / 10
                            && Math.abs(row - height / 2) < height / 5) {
                        value = 220 - (column + row & 31);
                    }
                    picture.y()[row * picture.yStride() + column] = (byte) (value + random.nextInt(5) - 2);
                }
            }
            for (var row = 0; row < height / 2; row++) {
                for (var column = 0; column < width / 2; column++) {
                    var at = row * picture.uvStride() + column;
                    picture.u()[at] = (byte) (100 + scene * 20 + (column + index & 31));
                    picture.v()[at] = (byte) (140 - scene * 20 + (row - index & 31));
                }
            }
            frames.add(new VideoFrame(picture, index, 1, false));
        }
        return frames;
    }

    /**
     * Returns frames whose timestamps are their indices: a page of glyphs a window moves over, with one textured
     * picture between, so that an encoder switches its tools for screen content on and off.
     *
     * @param width the width, even
     * @param height the height, even
     * @param count the number of frames
     * @return the frames
     */
    public static List<VideoFrame> screen(int width, int height, int count) {
        var frames = frames(width, height, count, count);
        for (var index = 0; index < count; index++) {
            if (index == 2) {
                continue;
            }
            var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
            for (var row = 0; row < height; row++) {
                for (var column = 0; column < width; column++) {
                    var glyph = column % 24 < 10 && row % 20 < 12 && (column % 24 * 7 + row % 20 * 5) % 11 < 6;
                    var left = (20 + index * 30) % (width / 2);
                    var top = (40 + index * 12) % (height / 2);
                    var window = column >= left && column < left + 80 && row >= top && row < top + 50;
                    var chroma = row / 2 * picture.uvStride() + column / 2;
                    picture.y()[row * picture.yStride() + column] = (byte) (window ? 90 + column / 40 * 20 : glyph ? 30 : 235);
                    picture.u()[chroma] = (byte) (window ? 90 : 128);
                    picture.v()[chroma] = (byte) (window ? 170 : 128);
                }
            }
            frames.set(index, new VideoFrame(picture, index, 1, false));
        }
        return frames;
    }

    private final String name;
    private final Factory factory;
    private final List<VideoFrame> frames;
    private final Hook hook;
    private final Map<Integer, List<String>> without = new HashMap<>();
    private final Map<Integer, List<String>> before = new HashMap<>();

    private InterruptedVideoEncoder(Case input) {
        this.name = input.name();
        this.factory = input.factory();
        this.frames = input.frames();
        this.hook = input.hook();
    }

    /**
     * Interrupts an encoder at no more than {@code points} of its unit checks, evenly spread, and a few times from
     * another thread.
     *
     * @param input the encoder and its frames
     * @param points the most unit checks to interrupt at
     * @return the number of unit checks the calling thread made in a run without an interrupt
     */
    public static int check(Case input, int points) throws Exception {
        return new InterruptedVideoEncoder(input).check(points);
    }

    private int check(int points) throws Exception {
        var expected = run(frames.size(), -1, 0, Then.RETRY);
        if (expected.interrupts() != 0) {
            throw new AssertionFailedError(name + ": interrupted without an interrupt");
        }
        var count = Math.min(points, expected.checks());
        for (var index = 0; index < count; index++) {
            var point = 1 + (int) ((long) index * expected.checks() / count);
            var then = Then.values()[index % 3];
            var actual = run(frames.size(), -1, point, then);
            var wanted = actual.frame() < 0 || then == Then.RETRY ? expected.packets()
                    : then == Then.DROP ? without(actual.frame()) : before(actual.frame());
            compare(wanted, actual.packets(), "interrupted at check " + point + " of " + expected.checks()
                    + (actual.frame() < 0 ? "" : " in frame " + actual.frame()) + ", then " + then);
        }
        var calls = new TimedInterrupts(name, 61, 12, false);
        compare(expected.packets(), timed(calls.measure()), "timed");
        for (var round = 0; round < Math.min(3, points); round++) {
            compare(expected.packets(), timed(calls.interrupt()), "interrupted from another thread, round " + round);
        }
        calls.report();
        return expected.checks();
    }

    private List<String> without(int frame) throws Exception {
        if (!without.containsKey(frame)) {
            without.put(frame, run(frames.size(), frame, 0, Then.RETRY).packets());
        }
        return without.get(frame);
    }

    private List<String> before(int frame) throws Exception {
        if (!before.containsKey(frame)) {
            before.put(frame, run(frame, frame, 0, Then.RETRY).packets());
        }
        return before.get(frame);
    }

    private void compare(List<String> expected, List<String> actual, String how) {
        if (expected.equals(actual)) {
            return;
        }
        var at = 0;
        while (at < expected.size() && at < actual.size() && expected.get(at).equals(actual.get(at))) {
            at++;
        }
        throw new AssertionFailedError(name + " " + how + ": " + actual.size() + " packets for " + expected.size()
                + ", packet " + at + " is " + (at < actual.size() ? actual.get(at) : "missing") + " for "
                + (at < expected.size() ? expected.get(at) : "none"));
    }

    /**
     * Encodes the first {@code end} frames but {@code skipped} (whose hook runs), interrupted at the {@code point}-th
     * check, or never for 0.
     */
    private Run run(int end, int skipped, int point, Then then) throws Exception {
        var packets = new ArrayList<String>();
        var interrupts = new int[1];
        var interrupted = -1;
        int left;
        try (var encoder = factory.create()) {
            ParallelBands.interruptAt(point == 0 ? Integer.MAX_VALUE : point);
            try {
                for (var index = 0; index <= Math.min(end, frames.size() - 1); index++) {
                    hook.before(encoder, index);
                    if (index == end || index == skipped) {
                        continue;
                    }
                    var frame = frames.get(index);
                    try {
                        encoder.encode(frame);
                    } catch (InterruptedException interrupt) {
                        seen(interrupts);
                        if (encoder.poll() != null) {
                            throw new AssertionFailedError(name + ": a packet of an interrupted encode");
                        }
                        interrupted = index;
                        if (then == Then.DROP) {
                            continue;
                        }
                        if (then == Then.FINISH) {
                            break;
                        }
                        // a second interrupt, some units into the same frame again
                        ParallelBands.interruptAt(1 + point * 7 % 23);
                        retry(interrupts, () -> encoder.encode(frame));
                        ParallelBands.disarm();
                    }
                    drain(encoder, packets, interrupts);
                }
                while (true) {
                    try {
                        encoder.finish();
                        break;
                    } catch (InterruptedException interrupt) {
                        seen(interrupts);
                        drain(encoder, packets, interrupts);
                    }
                }
                drain(encoder, packets, interrupts);
            } finally {
                left = ParallelBands.disarm();
            }
            encoder.finish();
            if (encoder.poll() != null) {
                throw new AssertionFailedError(name + ": a packet after the end");
            }
        }
        return new Run(packets, point == 0 ? Integer.MAX_VALUE - left : 0, interrupts[0], interrupted);
    }

    /** Encodes every frame while another thread interrupts this one at random moments of its calls. */
    private List<String> timed(TimedInterrupts calls) throws Exception {
        var packets = new ArrayList<String>();
        try (var encoder = factory.create()) {
            for (var index = 0; index < frames.size(); index++) {
                hook.before(encoder, index);
                var frame = frames.get(index);
                calls.call(() -> {
                    encoder.encode(frame);
                    return null;
                });
                drain(encoder, packets, calls);
            }
            calls.call(() -> {
                encoder.finish();
                return null;
            });
            drain(encoder, packets, calls);
        }
        return packets;
    }

    private static void retry(int[] interrupts, Throwing.Runnable call) throws Exception {
        while (true) {
            try {
                call.run();
                return;
            } catch (InterruptedException _) {
                interrupts[0]++;
            }
        }
    }

    private void seen(int[] interrupts) {
        if (Thread.currentThread().isInterrupted()) {
            throw new AssertionFailedError(name + ": the interrupt status is set after the throw");
        }
        interrupts[0]++;
    }

    private static void drain(VideoEncoder encoder, List<String> packets, TimedInterrupts calls) throws Exception {
        for (var packet = calls.call(encoder::poll); packet != null; packet = calls.call(encoder::poll)) {
            packets.add(describe(packet));
        }
    }

    private void drain(VideoEncoder encoder, List<String> packets, int[] interrupts) throws Exception {
        while (true) {
            Packet packet;
            try {
                packet = encoder.poll();
            } catch (InterruptedException interrupt) {
                interrupts[0]++;
                continue;
            }
            if (packet == null) {
                return;
            }
            packets.add(describe(packet));
        }
    }

    private static String describe(Packet packet) {
        var crc = new CRC32();
        crc.update(packet.data());
        return packet.pts() + "/" + packet.dts() + "+" + packet.duration() + " " + packet.flags() + " "
                + packet.data().length + ":" + Long.toHexString(crc.getValue()) + " " + packet.sideData();
    }
}

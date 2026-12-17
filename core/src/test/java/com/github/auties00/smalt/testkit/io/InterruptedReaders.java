package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.image.PictureDump;
import com.github.auties00.smalt.track.Packet;
import org.opentest4j.AssertionFailedError;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks the rule every Smalt reader keeps: a call that ended with {@link InterruptedException} had no effect, so the
 * same call made again returns what an uninterrupted run returns, and any other call works as if it had never been
 * made.
 */
public final class InterruptedReaders {
    private InterruptedReaders() {
        throw new AssertionError();
    }

    /**
     * Interrupts a later unit of work of a call.
     */
    public interface Interrupter {
        /**
         * Arms the interrupt.
         *
         * @param point the number of the unit of work to interrupt, from 1
         */
        void arm(int point);

        /**
         * Takes back an interrupt that no unit of work saw.
         */
        void disarm();
    }

    /**
     * Returns an interrupter of the reads of a source.
     *
     * @param source the source
     * @return the interrupter
     */
    public static Interrupter reads(SimulatedSource source) {
        return new Interrupter() {
            @Override
            public void arm(int point) {
                source.interruptRead(point);
            }

            @Override
            public void disarm() {
                source.disarm();
            }
        };
    }

    /**
     * Returns an interrupter of the checks the calling thread makes ({@link ParallelBands#checkStop()}).
     *
     * @return the interrupter
     */
    public static Interrupter checks() {
        return new Interrupter() {
            @Override
            public void arm(int point) {
                ParallelBands.interruptAt(point);
            }

            @Override
            public void disarm() {
                ParallelBands.disarm();
            }
        };
    }

    /**
     * Makes a call until it gets through, interrupting it at its first unit of work, its second and so on, so that each
     * retry is interrupted later than the one before. Past the first points the steps grow, which bounds the retries
     * of a call that scans a whole source.
     *
     * @param <T> the result type
     * @param behavior what is interrupted, for the failure message
     * @param interrupter arms the interrupts
     * @param call the call
     * @param interrupted runs after every interrupt, before the retry
     * @return the result of the call that was not interrupted
     */
    public static <T> T insist(String behavior, Interrupter interrupter, Throwing.Supplier<T> call,
                               Throwing.Runnable interrupted) throws Exception {
        for (var point = 1; ; point += 1 + point / 8) {
            interrupter.arm(point);
            try {
                return call.get();
            } catch (InterruptedException expected) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new AssertionFailedError(behavior + ": the interrupt status is set after the throw");
                }
            } finally {
                interrupter.disarm();
            }
            interrupted.run();
        }
    }

    /**
     * Makes a call until it gets through, as {@link #insist(String, Interrupter, Throwing.Supplier, Throwing.Runnable)}
     * does, with nothing between the retries.
     *
     * @param <T> the result type
     * @param behavior what is interrupted, for the failure message
     * @param interrupter arms the interrupts
     * @param call the call
     * @return the result of the call that was not interrupted
     */
    public static <T> T insist(String behavior, Interrupter interrupter, Throwing.Supplier<T> call) throws Exception {
        return insist(behavior, interrupter, call, () -> {
        });
    }
    /**
     * Makes a call until it gets through, as {@link #insist(String, Interrupter, Throwing.Supplier)} does, with points
     * that double from one retry to the next: together the retries cost about two calls more, for a call that decodes
     * much.
     *
     * @param <T> the result type
     * @param behavior what is interrupted, for the failure message
     * @param first the first point to interrupt
     * @param interrupter arms the interrupts
     * @param call the call
     * @return the result of the call that was not interrupted
     */
    public static <T> T insistDoubling(String behavior, int first, Interrupter interrupter, Throwing.Supplier<T> call)
            throws Exception {
        var next = new int[]{first};
        return insist(behavior, new Interrupter() {
            @Override
            public void arm(int point) {
                interrupter.arm(next[0]);
                next[0] *= 2;
            }

            @Override
            public void disarm() {
                interrupter.disarm();
            }
        }, call);
    }

    /**
     * Interrupts every wait of a demuxer in turn and compares what it returns, from where it is, after seeks to times
     * over the whole presentation and after seeks given up, with a demuxer that is not interrupted.
     *
     * @param plain the demuxer that is not interrupted, over the same content
     * @param demuxer the demuxer, where {@code plain} is
     * @param interrupter arms the interrupts of the waits of {@code demuxer}
     * @param seeks how many times to seek to; not used when the demuxer cannot seek
     */
    public static void assertRetries(Demuxer plain, Demuxer demuxer, Interrupter interrupter, int seeks)
            throws Exception {
        assertSameRest(plain, demuxer, interrupter);
        if (!plain.isSeekable()) {
            return;
        }
        var duration = Math.max(1_000_000, insist("duration", interrupter, demuxer::durationMicros));
        for (var index = 0; index < seeks; index++) {
            var target = duration * (2L * index - 1) / (2L * seeks - 4);
            plain.seek(target);
            insist("seek to " + target, interrupter, () -> {
                demuxer.seek(target);
                return null;
            });
            for (var count = 0; count < 3; count++) {
                assertEquals(line(plain.read()), line(demuxer.read()));
            }
            var elsewhere = duration - target;
            for (var point = 1; point < 40; point += 1 + point / 2) {
                interrupter.arm(point);
                try {
                    demuxer.seek(elsewhere);
                } catch (InterruptedException expected) {
                    // the demuxer is where it was
                    continue;
                } finally {
                    interrupter.disarm();
                }
                plain.seek(elsewhere);
                break;
            }
            assertSameRest(plain, demuxer, interrupter);
        }
    }

    private static void assertSameRest(Demuxer plain, Demuxer demuxer, Interrupter interrupter) throws Exception {
        Packet expected;
        do {
            expected = plain.read();
            assertEquals(line(expected), line(insist("read", interrupter, demuxer::read)));
        } while (expected != null);
    }

    private static String line(Packet packet) {
        if (packet == null) {
            return "end";
        }
        var sideData = packet.sideData();
        return packet.trackId() + " " + packet.pts() + " " + packet.dts() + " " + packet.duration() + " "
                + packet.flags() + " " + Arrays.hashCode(packet.data()) + " "
                + sideData.newCodecConfig().map(Arrays::hashCode).orElse(0) + " " + sideData.discardStart() + " "
                + sideData.discardEnd();
    }

    /**
     * A reader of a stream, whose outputs are compared as the objects {@link #read()} makes of them.
     */
    public interface Stream {
        /**
         * Reads on.
         *
         * @return what the reader returned, in a form that can be compared, or {@code null} at the end
         */
        Object read() throws Exception;

        /**
         * Seeks.
         *
         * @param micros the time
         */
        void seek(long micros) throws Exception;
    }

    /**
     * Interrupts the waits of a reader in turn, all of them for the first reads, and compares what it returns with a
     * reader that is not interrupted: from the start to the end, then after seeks, after seeks given up and after reads
     * given up for a seek. A failure must be the same for both.
     *
     * @param plain the reader that is not interrupted, at its start
     * @param reader the reader over the same content, at its start
     * @param interrupter arms the interrupts of the waits of {@code reader}
     * @param span the duration in microseconds to seek in, or a negative number when the readers cannot seek
     */
    public static void assertRetries(Stream plain, Stream reader, Interrupter interrupter, long span) throws Exception {
        var ends = 0;
        for (var index = 0; ends < 2; index++) {
            var expected = outcome(plain::read);
            var actual = index < 3 ? insist("read " + index, interrupter, () -> outcome(reader::read))
                    : index < 40 || index % 10 == 0 ? insistDoubling("read " + index, 1 + index % 7, interrupter,
                            () -> outcome(reader::read))
                    : outcome(reader::read);
            assertEquals(expected, actual, "read " + index);
            if (expected.equals("end") || expected instanceof Failure) {
                ends++;
            }
        }
        for (var index = 0; span >= 0 && index < 3; index++) {
            var target = span * index / 3;
            assertEquals(outcome(seek(plain, target)), insistDoubling("seek to " + target, 1 + index, interrupter,
                    () -> outcome(seek(reader, target))));
            assertEquals(outcome(plain::read), outcome(reader::read), "after a seek to " + target);
            var elsewhere = span - target;
            for (var point = 1; point < 40; point += 1 + point) {
                if (interrupted(interrupter, point, seek(reader, elsewhere))) {
                    assertEquals(outcome(plain::read), outcome(reader::read), "after a seek given up");
                } else {
                    outcome(seek(plain, elsewhere));
                    break;
                }
            }
            assertEquals(outcome(plain::read), outcome(reader::read), "after the last seek");
            if (interrupted(interrupter, 1 + index, reader::read)) {
                assertEquals(outcome(seek(plain, target)), outcome(seek(reader, target)));
            } else {
                outcome(plain::read);
            }
            assertEquals(outcome(plain::read), outcome(reader::read), "after a read given up");
        }
    }

    private record Failure(String text) {
    }

    private static Throwing.Supplier<Object> seek(Stream stream, long micros) {
        return () -> {
            stream.seek(micros);
            return "sought";
        };
    }

    private static Object outcome(Throwing.Supplier<Object> call) throws Exception {
        try {
            var result = call.get();
            return result == null ? "end" : result;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            return new Failure(failure.toString());
        }
    }

    private static boolean interrupted(Interrupter interrupter, int point, Throwing.Supplier<Object> call)
            throws Exception {
        interrupter.arm(point);
        try {
            outcome(call);
            return false;
        } catch (InterruptedException expected) {
            return true;
        } finally {
            interrupter.disarm();
        }
    }

    /**
     * Interrupts every wait of a page reader in turn and compares what it returns for each page with a reader that is
     * not interrupted. A page that fails must fail the same way.
     *
     * @param plain the reader that is not interrupted, over the same content
     * @param reader the reader
     * @param interrupter arms the interrupts of the waits of {@code reader}
     */
    public static void assertRetries(PageReader plain, PageReader reader, Interrupter interrupter) throws Exception {
        assertEquals(plain.pageCount(), reader.pageCount());
        var last = Math.min(plain.pageCount(), 4) - 1;
        for (var page = last; page >= 0; page--) {
            var index = page;
            assertEquals(page(() -> plain.probe(index)), insist("probe of page " + index, interrupter,
                    () -> page(() -> reader.probe(index))));
            assertEquals(page(() -> plain.read(index)), insist("read of page " + index, interrupter,
                    () -> page(() -> reader.read(index))));
        }
        // a page given up for another one
        interrupter.arm(2);
        try {
            page(() -> reader.read(0));
        } catch (InterruptedException expected) {
            // the reader goes on
        } finally {
            interrupter.disarm();
        }
        assertEquals(page(() -> plain.read(last)), page(() -> reader.read(last)));
    }

    private static Object page(Throwing.Supplier<?> call) throws Exception {
        try {
            var result = call.get();
            return result instanceof DecodedImage image ? PictureDump.image(image) : result;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            return failure.toString();
        }
    }
}

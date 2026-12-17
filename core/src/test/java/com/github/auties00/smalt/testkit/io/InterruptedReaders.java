package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Throwing;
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
     * Returns whether a failure is the refusal of a reader that does not keep the rule yet and still ends with its
     * first interrupt.
     *
     * @param failure the failure
     * @return {@code true} for the {@link IllegalStateException} of {@code InterruptGuard}
     */
    public static boolean isRefusal(Throwable failure) {
        return failure instanceof IllegalStateException && failure.getMessage() != null
                && failure.getMessage().startsWith("an earlier call of this reader was interrupted");
    }

    /**
     * Interrupts a call of a reader that still runs on {@code InterruptGuard} and checks that the reader is unusable
     * afterwards.
     *
     * @param behavior what is interrupted, for the failure message
     * @param arm makes a later unit of work of the reader see an interrupt: an armed
     * {@linkplain SimulatedSource#interruptNextRead() source} or the interrupt status of the thread
     * @param call the call to interrupt, repeated until it throws or returns {@code null}
     * @param later the calls that must be refused afterwards
     * @return {@code true} if a call was interrupted, {@code false} if the reader finished without one, having read
     * everything before
     */
    public static boolean check(String behavior, Throwing.Runnable arm, Throwing.Supplier<?> call,
                                Throwing.Runnable... later) throws Exception {
        arm.run();
        try {
            while (call.get() != null) {
                // goes on to the unit of work that sees the interrupt
            }
            return false;
        } catch (InterruptedException expected) {
            if (Thread.currentThread().isInterrupted()) {
                throw new AssertionFailedError(behavior + ": the interrupt status is set after the throw");
            }
        } finally {
            // an interrupt no call saw
            Thread.interrupted();
        }
        for (var index = 0; index < later.length; index++) {
            try {
                later[index].run();
            } catch (IllegalStateException expected) {
                continue;
            }
            throw new AssertionFailedError(behavior + ": call " + index + " after the interrupted one went on instead of"
                    + " throwing IllegalStateException");
        }
        return true;
    }
}

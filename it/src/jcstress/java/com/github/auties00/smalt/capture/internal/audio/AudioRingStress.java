package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.capture.exception.CaptureException;
import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Arbiter;
import org.openjdk.jcstress.annotations.Expect;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.III_Result;
import org.openjdk.jcstress.infra.results.II_Result;
import org.openjdk.jcstress.infra.results.I_Result;

/**
 * The races of the lock-free {@link AudioRing} of a capture session: a device thread appending, and overrunning the
 * ring, against a reader; the reader's wake-up when frames arrive; and a close against a waiting reader. Each frame
 * carries its value on the first channel and the value plus 100 on the second, so a frame copied while it was
 * overwritten shows.
 */
public final class AudioRingStress {
    private AudioRingStress() {
    }

    /**
     * Frames of two channels, the first channel counting up from {@code from}.
     */
    private static float[] frames(int from, int count) {
        var samples = new float[count * 2];
        for (var i = 0; i < count; i++) {
            samples[2 * i] = from + i;
            samples[2 * i + 1] = from + i + 100;
        }
        return samples;
    }

    /**
     * Reads two frames and returns the first values, and whether each frame is whole, into a result.
     */
    private static void readTwo(AudioRing ring, III_Result result) {
        var out = new float[4];
        try {
            if (ring.read(out, 0, 2) != 2) {
                result.r3 = -1;
                return;
            }
        } catch (CaptureException | InterruptedException exception) {
            result.r3 = -2;
            return;
        }
        result.r1 = (int) out[0];
        result.r2 = (int) out[2];
        result.r3 = out[1] == out[0] + 100 && out[3] == out[2] + 100 ? 1 : 0;
    }

    @JCStressTest
    @Outcome(id = "1, 2, 1", expect = Expect.ACCEPTABLE, desc = "the first two frames, read before the overrun")
    @Outcome(id = "3, 4, 1", expect = Expect.ACCEPTABLE, desc = "the oldest two of the four frames the overrun kept")
    @Outcome(expect = Expect.FORBIDDEN, desc = "a torn frame, frames out of order, or a frame the overrun dropped")
    @State
    public static class WrapAndOverrun {
        private final AudioRing ring = new AudioRing(2, 4);

        @Actor
        public void device() {
            ring.append(frames(1, 3), 0, 3, 1);
            ring.append(frames(4, 3), 0, 3, 4);
        }

        @Actor
        public void reader(III_Result result) {
            readTwo(ring, result);
        }
    }

    @JCStressTest
    @Outcome(id = "6, 1", expect = Expect.ACCEPTABLE, desc = "every frame is read, counted as dropped, or queued")
    @Outcome(expect = Expect.FORBIDDEN, desc = "a frame lost without being counted, or counted twice")
    @State
    public static class OverrunAccounting {
        private final AudioRing ring = new AudioRing(2, 4);
        private int read;

        @Actor
        public void device() {
            ring.append(frames(1, 3), 0, 3, 1);
            ring.append(frames(4, 3), 0, 3, 4);
        }

        @Actor
        public void reader() {
            var out = new float[4];
            try {
                read = Math.max(0, ring.read(out, 0, 2));
            } catch (CaptureException | InterruptedException exception) {
                read = -100;
            }
        }

        @Arbiter
        public void arbiter(II_Result result) {
            result.r1 = (int) (read + ring.dropped() + ring.size());
            result.r2 = ring.head() == 6 ? 1 : 0;
        }
    }

    @JCStressTest
    @Outcome(id = "1", expect = Expect.ACCEPTABLE, desc = "the waiting reader got the frame appended after it")
    @Outcome(expect = Expect.FORBIDDEN, desc = "the reader missed the frame")
    @State
    public static class ReaderWakeUp {
        private final AudioRing ring = new AudioRing(2, 8);

        @Actor
        public void reader(I_Result result) {
            var out = new float[2];
            try {
                result.r1 = ring.read(out, 0, 1) == 1 && out[0] == 7 && out[1] == 107 ? 1 : 0;
            } catch (CaptureException | InterruptedException exception) {
                result.r1 = -1;
            }
        }

        @Actor
        public void device() {
            ring.append(frames(7, 1), 0, 1, 7);
        }
    }

    @JCStressTest
    @Outcome(id = "-1", expect = Expect.ACCEPTABLE, desc = "the reader waiting on an empty ring returns the end")
    @Outcome(expect = Expect.FORBIDDEN, desc = "the reader returned anything else")
    @State
    public static class CloseWakesReader {
        private final AudioRing ring = new AudioRing(2, 8);

        @Actor
        public void reader(I_Result result) {
            try {
                result.r1 = ring.read(new float[2], 0, 1);
            } catch (CaptureException | InterruptedException exception) {
                result.r1 = -2;
            }
        }

        @Actor
        public void close() {
            ring.close();
        }
    }
}

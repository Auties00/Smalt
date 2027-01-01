package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.sim.VirtualTime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads a session of a simulated world on a thread of its own, as an application does, and compares each frame with
 * the sound the world plays.
 */
final class SimRecorder {
    /** The sound of the world. */
    @FunctionalInterface
    interface Sound {
        /** Returns the sample of a channel at a frame of the device. */
        float sample(long frame, int channel);
    }

    /** Tells when the device recorded a frame, on the clock of the world. */
    @FunctionalInterface
    interface Clock {
        long nanos(long frame);
    }

    /** How far a frame is looked for beyond the time that passed since the last right one, in frames: two seconds. */
    private static final int SEARCH = 2 * 48_000;

    /** The frames in a row that must fit before a place in the sound counts as found. */
    private static final int ANCHOR = 24;

    private final AudioCaptureSession session;

    private final Sound sound;

    private final List<String> failures = new ArrayList<>();

    private final List<float[]> pending = new ArrayList<>();

    private boolean ended;

    /** When the first read failed, or -1. */
    private long failedNanos = -1;

    /** Until when the reader takes no more. */
    private volatile long pausedNanos;

    private long frames;

    private long right;

    /** When the last right frame came. */
    private long rightNanos = VirtualTime.nanoTime();

    /** The frames that are not the sound's: zeros, and others. */
    private long silent;

    private long wrong;

    /** The searches in a row that found nothing. */
    private int misses;

    /** The frames that are not silent, whatever they are, and when the last one came. */
    private long heard;

    private long heardNanos = -1;

    private long lost;

    private int breaks;

    private long next = -1;

    /** The stamp of a frame less its place in the sound, in microseconds. */
    private double offset = Double.NaN;

    private double stampError;

    private final Clock clock;

    /** The largest difference between the age the session gives a frame and the true one, in microseconds. */
    private long delayError;

    private long firstFrame = -1;

    /** The largest difference between a stamp and the true time since the session opened, in microseconds. */
    private long timeError;

    private final long openedNanos = VirtualTime.nanoTime();

    /** The last second, for a sound that is not compared frame by frame. */
    private final float[][] tail;

    private long tailed;

    private long overruns;

    /**
     * Starts reading.
     *
     * @param session the session
     * @param sound the sound of the world
     * @param clock when the device recorded it, or {@code null} to leave the delay unjudged
     */
    SimRecorder(AudioCaptureSession session, Sound sound, Clock clock) {
        this.clock = clock;
        this.session = session;
        tail = new float[session.channels()][session.sampleRate()];
        this.sound = sound;
        Thread.ofPlatform().daemon().name("recorder").start(this::read);
    }

    private void read() {
        var channels = session.channels();
        var part = new float[session.periodFrames() * channels];
        // a session that fails for ever does not end this loop by itself
        while (failures.size() < 5) {
            try {
                var pause = pausedNanos - VirtualTime.nanoTime();
                if (pause > 0) {
                    Thread.sleep(pause / 1_000_000);
                }
                var count = session.read(part, 0, session.periodFrames());
                if (count < 0) {
                    ended = true;
                    return;
                }
                take(part, count, channels, session.timestampMicros(), session.delayMicros());
            } catch (CaptureException failure) {
                failures.add(failure.getClass().getSimpleName());
                failedNanos = failedNanos < 0 ? VirtualTime.nanoTime() : failedNanos;
            } catch (InterruptedException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }

    private synchronized void take(float[] part, int count, int channels, long stamp, long delay) {
        frames += count;
        var before = next;
        for (var frame = 0; frame < count; frame++) {
            var sample = new float[channels];
            System.arraycopy(part, frame * channels, sample, 0, channels);
            pending.add(sample);
            for (var channel = 0; channel < channels; channel++) {
                tail[channel][(int) (tailed % tail[channel].length)] = sample[channel];
            }
            tailed++;
            if (Math.abs(sample[0]) > 0.01) {
                heard++;
                heardNanos = VirtualTime.nanoTime();
            }
        }
        while (!pending.isEmpty()) {
            if (next >= 0 && fits(pending.getFirst(), next)) {
                pending.removeFirst();
                next++;
                right++;
                rightNanos = VirtualTime.nanoTime();
                continue;
            }
            if (pending.size() < ANCHOR) {
                break;
            }
            var found = search();
            if (found < 0) {
                if (pending.getFirst()[0] == 0) {
                    pending.removeFirst();
                    silent++;
                } else {
                    // a sound that is not the world's, such as one at another rate, is not searched frame by frame
                    var dropped = Math.min(pending.size(), ++misses < 20 ? 1 : 4_800);
                    pending.subList(0, dropped).clear();
                    wrong += dropped;
                }
                continue;
            }
            if (next >= 0) {
                breaks++;
                lost += found - next;
            } else {
                firstFrame = found;
            }
            next = found;
            misses = 0;
        }
        if (before >= 0 && firstFrame >= 0 && pending.isEmpty()) {
            if (clock != null) {
                var age = (VirtualTime.nanoTime() - clock.nanos(next - count)) / 1_000;
                delayError = Math.max(delayError, Math.abs(delay - age));
                // the clock of a session starts when it opens, or with the first frame when that was recorded before
                var origin = Math.min(openedNanos, clock.nanos(firstFrame));
                timeError = Math.max(timeError, Math.abs(stamp - (clock.nanos(next - count) - origin) / 1_000));
            }
            // the time of the first frame read, against its place in the sound
            var expected = (next - count) * 1_000_000.0 / session.sampleRate();
            if (Double.isNaN(offset)) {
                offset = stamp - expected;
            }
            stampError = Math.max(stampError, Math.abs(stamp - expected - offset));
        }
        overruns = session.overruns();
    }

    private boolean fits(float[] frame, long position) {
        for (var channel = 0; channel < frame.length; channel++) {
            if (frame[channel] != sound.sample(position, channel)) {
                return false;
            }
        }
        return true;
    }

    /** Finds the place of the pending frames, the nearest one after the last frame. */
    private long search() {
        if (pending.stream().limit(ANCHOR).allMatch(frame -> frame[0] == 0)) {
            return -1;
        }
        var from = Math.max(0, next);
        var end = from + (VirtualTime.nanoTime() - rightNanos) * session.sampleRate() / 1_000_000_000L + SEARCH;
        for (var position = from; position < end; position++) {
            var all = true;
            for (var index = 0; index < ANCHOR && all; index++) {
                all = fits(pending.get(index), position + index);
            }
            if (all) {
                return position;
            }
        }
        return -1;
    }

    /** {@return the frames of the sound that came so far} */
    long right() {
        return right;
    }

    /** {@return the frames that were not silent so far} */
    long heard() {
        return heard;
    }

    /** {@return the last second, in order} */
    float[][] tail() {
        var ordered = new float[tail.length][tail[0].length];
        for (var channel = 0; channel < tail.length; channel++) {
            for (var frame = 0; frame < tail[channel].length; frame++) {
                ordered[channel][frame] = tail[channel][(int) ((tailed + frame) % tail[channel].length)];
            }
        }
        return ordered;
    }

    /** Has the reader take nothing for a while. */
    void pause(long millis) {
        pausedNanos = VirtualTime.nanoTime() + millis * 1_000_000;
    }

    /** {@return the milliseconds from a time to the first failure, or -1 without one} */
    long failedMillis(long sinceNanos) {
        return failedNanos < 0 ? -1 : (failedNanos - sinceNanos) / 1_000_000;
    }

    /** {@return whether the session gave its failure or its end} */
    boolean over() {
        return ended || !failures.isEmpty();
    }

    /** Puts what was recorded into a scenario's result. */
    void report(Map<String, Object> result) {
        result.put("frames", frames);
        result.put("right", right);
        result.put("wrong", wrong);
        result.put("silent", silent);
        result.put("heard", heard);
        result.put("breaks", breaks);
        result.put("lost", lost);
        result.put("overruns", overruns);
        result.put("stampErrorMicros", (long) stampError);
        result.put("delayErrorMicros", delayError);
        result.put("timeErrorMicros", timeError);
        if (clock != null) {
            // a sound that never came starts and ends too late for any limit
            result.put("startMillis", firstFrame < 0 ? Long.MAX_VALUE : (clock.nanos(firstFrame) - openedNanos) / 1_000_000);
            result.put("endMillis", firstFrame < 0 ? Long.MAX_VALUE : (VirtualTime.nanoTime() - clock.nanos(next)) / 1_000_000);
        }
        result.put("quietMillis", heardNanos < 0 ? -1L : (VirtualTime.nanoTime() - heardNanos) / 1_000_000);
        result.put("failures", List.copyOf(failures));
        result.put("ended", ended);
    }
}

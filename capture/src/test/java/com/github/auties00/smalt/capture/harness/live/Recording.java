package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.capture.internal.macos.TapTrace;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads a session on a thread of its own and keeps what came, in memory only: the sound, the stamp and the overruns of
 * each read, and the failures.
 */
final class Recording implements AutoCloseable {
    /** The longest recording, in seconds. */
    private static final int LONGEST = 60;

    private final AudioCaptureSession session;

    private final float[] samples;

    private final Thread thread;

    private final List<long[]> reads = new ArrayList<>();

    private final List<String> failures = new ArrayList<>();

    private volatile int frames;

    private volatile boolean ended;

    private volatile long lastNanos = System.nanoTime();

    /**
     * Starts reading.
     *
     * @param session the session, which this recording closes
     */
    Recording(AudioCaptureSession session) {
        this.session = session;
        samples = new float[session.sampleRate() * session.channels() * LONGEST];
        thread = Thread.ofPlatform().daemon().priority(Thread.MAX_PRIORITY).name("recording").start(this::read);
    }

    private void read() {
        var period = session.periodFrames();
        while (failures.size() < 5 && frames + period <= samples.length / session.channels()) {
            try {
                var count = session.read(samples, frames * session.channels(), period);
                if (count < 0) {
                    ended = true;
                    return;
                }
                lastNanos = System.nanoTime();
                synchronized (reads) {
                    reads.add(new long[]{frames, session.timestampMicros(), session.overruns()});
                }
                frames += count;
            } catch (CaptureException failure) {
                synchronized (failures) {
                    failures.add(failure.getClass().getSimpleName() + ": " + failure.getMessage());
                }
            } catch (InterruptedException stopped) {
                return;
            }
        }
    }

    AudioCaptureSession session() {
        return session;
    }

    int frames() {
        return frames;
    }

    /** {@return the time of a frame by the stamp of its read, in microseconds} */
    long micros(int frame) {
        synchronized (reads) {
            var read = reads.get(search(frame));
            return read[1] + (frame - read[0]) * 1_000_000 / session.sampleRate();
        }
    }

    /** Measures the callbacks and the rebuilds of a session that is a process tap of macOS. */
    void trace(CaseRun run, String name) {
        var trace = Platform.current() == Platform.MACOS ? TapTrace.of(session) : "";
        if (!trace.isEmpty()) {
            run.measure(name, trace);
        }
    }

    /** {@return whether a read reported the end} */
    boolean ended() {
        return ended;
    }

    /** {@return the failures the reads threw} */
    List<String> failures() {
        synchronized (failures) {
            return List.copyOf(failures);
        }
    }

    /** {@return the milliseconds since the last read that brought sound or silence} */
    long idleMillis() {
        return (System.nanoTime() - lastNanos) / 1_000_000;
    }

    /** {@return the channels recorded from a frame on} */
    float[][] sound(int from) {
        var end = frames;
        var channels = new float[session.channels()][Math.max(0, end - from)];
        for (var channel = 0; channel < channels.length; channel++) {
            for (var frame = from; frame < end; frame++) {
                channels[channel][frame - from] = samples[frame * channels.length + channel];
            }
        }
        return channels;
    }

    /**
     * Returns the frames the session says are missing around a frame: what it counts as overruns, or the time its
     * stamps jump by.
     *
     * @param at the frame
     * @return the frames counted, and those the stamps leave out
     */
    long[] reported(int at) {
        synchronized (reads) {
            var before = Math.max(0, search(at) - 3);
            var after = Math.min(reads.size() - 1, search(at) + 4);
            var first = reads.get(before);
            var last = reads.get(after);
            var elapsed = (last[1] - first[1]) * session.sampleRate() / 1_000_000;
            return new long[]{last[2] - first[2], elapsed - (last[0] - first[0])};
        }
    }

    private int search(int at) {
        var found = 0;
        for (var index = 0; index < reads.size() && reads.get(index)[0] <= at; index++) {
            found = index;
        }
        return found;
    }

    @Override
    public void close() throws InterruptedException {
        session.close();
        thread.join(5_000);
        Arrays.fill(samples, 0);
    }
}

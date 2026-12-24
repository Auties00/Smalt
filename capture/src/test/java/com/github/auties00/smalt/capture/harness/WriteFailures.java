package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.sim.VirtualTime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Writes to a session of a simulated world while its device goes away. */
final class WriteFailures {
    private WriteFailures() {
        throw new AssertionError();
    }

    /**
     * Writes for two seconds, makes the change, writes on for ten, and reports what the writes said.
     *
     * @param session the session
     * @param change the change
     * @param result receives the failures and whether later writes took the audio
     */
    static void report(AudioPlaybackSession session, Runnable change, Map<String, Object> result) {
        var failures = new ArrayList<String>();
        var after = new int[1];
        var last = new long[1];
        var failed = new long[1];
        Thread.ofPlatform().daemon().start(() -> {
            var part = new float[480 * session.channels()];
            while (failures.size() < 5) {
                try {
                    session.write(part, 0, 480);
                    if (!failures.isEmpty()) {
                        after[0]++;
                        // a session that ended takes and drops the audio at once
                        Thread.sleep(10);
                    }
                } catch (CaptureException failure) {
                    failures.add(failure.getClass().getSimpleName());
                    failed[0] = failed[0] == 0 ? VirtualTime.nanoTime() : failed[0];
                } catch (InterruptedException impossible) {
                    throw new AssertionError(impossible);
                }
                last[0] = VirtualTime.nanoTime();
            }
        });
        VirtualTime.advance(Duration.ofSeconds(2));
        var from = VirtualTime.nanoTime();
        change.run();
        VirtualTime.advance(Duration.ofSeconds(10));
        result.put("failures", List.copyOf(failures));
        result.put("failedMillis", failed[0] == 0 ? -1 : (failed[0] - from) / 1_000_000);
        result.put("writesAfter", after[0]);
        result.put("sinceWriteMillis", (VirtualTime.nanoTime() - last[0]) / 1_000_000);
    }
}

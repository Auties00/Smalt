package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that the device's side of the sessions allocates nothing once warm: the delivery of captured audio, which
 * overruns the ring, and the rendering of played audio with its delay report. A device thread runs them on a real-time
 * thread, where an allocation may start a collection.
 */
@DisplayName("audio ring device side allocation")
class RingAllocationTest {
    /**
     * The calls before the measured ones, enough for the JIT to compile them.
     */
    private static final int WARM = 200_000;

    /**
     * The measured calls.
     */
    private static final int MEASURED = 100_000;

    @Test
    @DisplayName("delivering captured audio allocates nothing once warm, also when the ring overruns")
    void deliver() {
        var bean = threadBean();
        var device = new AudioDevice.Input("allocation", "allocation", true, List.of());
        var session = new RingCaptureSession(device, StreamPlan.resolve(AudioStreamOptions.builder().build(), 48_000, 2));
        var block = new float[480 * 2];
        for (var i = 0; i < WARM; i++) {
            session.deliver(block, 480, i);
        }
        var thread = Thread.currentThread().threadId();
        var before = bean.getThreadAllocatedBytes(thread);
        for (var i = 0; i < MEASURED; i++) {
            session.deliver(block, 480, i);
        }
        assertEquals(0, bean.getThreadAllocatedBytes(thread) - before, "bytes allocated by " + MEASURED + " deliveries");
    }

    @Test
    @DisplayName("rendering played audio and reporting the device's delay allocate nothing once warm")
    void render() throws Exception {
        var bean = threadBean();
        var device = new AudioDevice.Output("allocation", "allocation", true, List.of());
        var session = new RingPlaybackSession(device, StreamPlan.resolve(AudioStreamOptions.builder().build(), 48_000, 2));
        var block = new float[480 * 2];
        var thread = Thread.currentThread().threadId();
        var measured = 0L;
        for (var round = 0; round < 2; round++) {
            var calls = round == 0 ? WARM : MEASURED;
            var before = bean.getThreadAllocatedBytes(thread);
            for (var i = 0; i < calls; i++) {
                if (i % 2 == 0) {
                    session.write(block, 0, 480);
                }
                session.render(block, 480);
                session.reportDeviceDelay(10_000_000L);
            }
            measured = bean.getThreadAllocatedBytes(thread) - before;
        }
        // the writer's calls run on the same thread here; they allocate nothing either
        assertEquals(0, measured, "bytes allocated by " + MEASURED + " renders");
    }

    private static com.sun.management.ThreadMXBean threadBean() {
        var bean = ManagementFactory.getThreadMXBean();
        Skip.unless(bean instanceof com.sun.management.ThreadMXBean, "env:allocation-counter",
                "the JVM counts no allocated bytes per thread");
        var counting = (com.sun.management.ThreadMXBean) bean;
        Skip.unless(counting.isThreadAllocatedMemorySupported() && counting.isThreadAllocatedMemoryEnabled(),
                "env:allocation-counter", "the JVM counts no allocated bytes per thread");
        return counting;
    }
}

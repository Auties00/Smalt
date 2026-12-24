package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.harness.FastWriter;
import com.github.auties00.smalt.capture.harness.sim.SimLinker;
import com.github.auties00.smalt.capture.harness.sim.SimMac;
import com.github.auties00.smalt.track.Rational;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static java.lang.foreign.ValueLayout.ADDRESS;

/** Writes to the sink of a camera extension that takes the pictures slowly: its queue is full in between. */
public final class MacVirtualCameraScenario implements Supplier<Map<String, Object>> {
    private static final int CAPACITY = 2;

    private static final Arena MEMORY = Arena.ofAuto();

    public MacVirtualCameraScenario() {
    }

    @Override
    public Map<String, Object> get() {
        SimMac.addDevice("speakers", 0, 2);
        var queue = new ArrayDeque<Object>();
        SimLinker.define("CMSimpleQueueGetCount", _ -> queue.size());
        SimLinker.define("CMSimpleQueueGetCapacity", _ -> CAPACITY);
        SimLinker.define("CMSimpleQueueEnqueue", arguments -> {
            if (queue.size() == CAPACITY) {
                // kCMSimpleQueueError_QueueIsFull
                return -12773;
            }
            queue.add(arguments[1]);
            return 0;
        });
        SimLinker.define("CVPixelBufferCreate", arguments -> give(arguments[5], MEMORY.allocate(8)));
        SimLinker.define("CVPixelBufferLockBaseAddress", _ -> 0);
        SimLinker.define("CVPixelBufferUnlockBaseAddress", _ -> 0);
        SimLinker.define("CVPixelBufferGetBaseAddress", _ -> MEMORY.allocate(4L * FastWriter.WIDTH * FastWriter.HEIGHT));
        SimLinker.define("CVPixelBufferGetBytesPerRow", _ -> 4L * FastWriter.WIDTH);
        SimLinker.define("CVPixelBufferGetWidth", _ -> (long) FastWriter.WIDTH);
        SimLinker.define("CVPixelBufferGetHeight", _ -> (long) FastWriter.HEIGHT);
        SimLinker.define("CFDictionaryCreate", _ -> MEMORY.allocate(8));
        SimLinker.define("CMVideoFormatDescriptionCreateForImageBuffer", arguments -> give(arguments[2], MEMORY.allocate(8)));
        SimLinker.define("CMSampleBufferCreateReadyWithImageBuffer", arguments -> give(arguments[4], MEMORY.allocate(8)));
        SimLinker.define("CMClockGetHostTimeClock", _ -> MEMORY.allocate(8));
        SimLinker.define("CMClockGetTime", arguments -> ((SegmentAllocator) arguments[0]).allocate(CmTime.LAYOUT));
        SimLinker.define("CMIODeviceStopStream", _ -> 0);
        var read = 0;
        var result = new LinkedHashMap<String, Object>();
        try (var session = new MacVirtualCameraSession(new VirtualCamera("sink", "a simulated sink"), 1, 2, MEMORY.allocate(8),
                FourCc.BGRA, FastWriter.WIDTH, FastWriter.HEIGHT, new Rational(200, 1))) {
            var writer = new FastWriter(session);
            for (var picture = 0; picture < 400; picture++) {
                writer.write();
                if (picture % 4 == 3 && queue.poll() != null) {
                    read++;
                }
            }
            result.put("written", writer.written());
            result.put("reported", writer.reported());
        }
        result.put("read", read + queue.size());
        return result;
    }

    private static int give(Object slot, MemorySegment value) {
        ((MemorySegment) slot).reinterpret(8).set(ADDRESS, 0, value);
        return 0;
    }
}

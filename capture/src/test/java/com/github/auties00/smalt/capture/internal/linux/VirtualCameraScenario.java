package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.harness.FastWriter;
import com.github.auties00.smalt.capture.harness.sim.SimLinker;
import com.github.auties00.smalt.track.Rational;

import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/** Writes to a node whose reader is slow: v4l2loopback answers EAGAIN while its buffers are full. */
public final class VirtualCameraScenario implements Supplier<Map<String, Object>> {
    /** The buffers of the node, v4l2loopback's default. */
    private static final int BUFFERS = 2;

    public VirtualCameraScenario() {
    }

    @Override
    public Map<String, Object> get() {
        var queue = new ArrayDeque<Integer>();
        var taken = new ArrayList<Boolean>();
        var writers = new FastWriter[1];
        SimLinker.define("write", arguments -> {
            var size = (long) arguments[2];
            if (queue.size() == BUFFERS) {
                SimLinker.errno(Posix.EAGAIN);
                return -1L;
            }
            queue.add(((MemorySegment) arguments[1]).reinterpret(size).get(JAVA_BYTE, 0) & 0xFF);
            taken.add(FastWriter.isPicture(((MemorySegment) arguments[1]).reinterpret(size).toArray(JAVA_BYTE), writers[0].written() - 1));
            return size;
        });
        SimLinker.define("close", _ -> 0);
        var size = FastWriter.WIDTH * FastWriter.HEIGHT * 3 / 2;
        var rate = new Rational(200, 1);
        var read = 0;
        var result = new LinkedHashMap<String, Object>();
        try (var session = new V4l2VirtualCameraSession(new VirtualCamera("/dev/video9", "a simulated node"), new Posix(), 9,
                FastWriter.WIDTH, FastWriter.HEIGHT, new V4l2VirtualCameraSession.OutputFormat(FastWriter.WIDTH, size, rate))) {
            var writer = new FastWriter(session);
            writers[0] = writer;
            for (var picture = 0; picture < 400; picture++) {
                writer.write();
                // the reader takes one picture of four
                if (picture % 4 == 3 && queue.poll() != null) {
                    read++;
                }
            }
            result.put("written", writer.written());
            result.put("reported", writer.reported());
        }
        result.put("read", read + queue.size());
        result.put("wrong", (int) taken.stream().filter(right -> !right).count());
        return result;
    }
}

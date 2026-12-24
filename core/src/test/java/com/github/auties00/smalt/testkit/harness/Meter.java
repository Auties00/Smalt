package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Counts what an operation costs, without a clock: the bytes every thread of the JVM allocates, the calls of the
 * {@code decode(Packet)} method of given decoder classes, and the bytes of the files it reads and writes. The bytes
 * read from a source are counted by {@link com.github.auties00.smalt.testkit.container.CountingSource}.
 *
 * <p>The calls and the file bytes come from the JDK's flight recorder ({@code jdk.MethodTiming}, {@code jdk.FileRead},
 * {@code jdk.FileWrite}), so the code under test runs as it is, without a wrapper or a hook; bytes read through
 * mapped memory or {@code transferTo} are not in them. A meter instruments its
 * classes while it is open; one test at a time may use one.
 */
public final class Meter implements AutoCloseable {
    /** The descriptor of {@code Decoder.decode(Packet)}, which sets it apart from the one-call overloads. */
    private static final String DECODE = "(Lcom/github/auties00/smalt/track/Packet;)V";

    /**
     * What an operation cost.
     *
     * @param allocated the bytes allocated by all threads
     * @param packets the calls of {@code decode(Packet)}
     * @param fileRead the bytes read from files
     * @param fileWritten the bytes written to files
     */
    public record Cost(long allocated, long packets, long fileRead, long fileWritten) {
    }

    private final String filter;
    private final Recording instrumentation;

    private Meter(List<Class<?>> decoders) {
        filter = decoders.stream().map(type -> type.getName() + "::decode").distinct()
                .collect(Collectors.joining(";"));
        // keeps the classes instrumented between the measurements
        instrumentation = recording();
        instrumentation.start();
    }

    /**
     * Returns a meter.
     *
     * @param decoders the classes of the decoders whose packets are counted, which are those a registry creates, for
     *        example {@code AudioDecoders.create(track).getClass()}; may be empty
     * @return the meter, which the caller closes
     */
    public static Meter of(List<Class<?>> decoders) {
        return new Meter(decoders);
    }

    /**
     * Runs an operation and returns what it cost.
     *
     * @param operation the operation
     * @return the cost
     */
    public Cost measure(Throwing.Runnable operation) throws Exception {
        long allocated;
        var file = Files.createTempFile(Scratch.directory("harness-meter"), "meter-", ".jfr");
        try (var recording = recording()) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO);
            recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
            recording.start();
            var before = allocatedBytes();
            operation.run();
            allocated = allocatedBytes() - before;
            recording.stop();
            recording.dump(file);
            return read(file, allocated);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private Recording recording() {
        var recording = new Recording();
        if (!filter.isEmpty()) {
            // the counters are cumulative: a chunk begins and ends with their values
            recording.enable("jdk.MethodTiming").with("filter", filter).with("period", "everyChunk");
        }
        return recording;
    }

    private static Cost read(Path file, long allocated) throws IOException {
        var first = new HashMap<String, Long>();
        var last = new HashMap<String, Long>();
        var events = new HashMap<String, Integer>();
        var fileRead = 0L;
        var fileWritten = 0L;
        try (var recording = new RecordingFile(file)) {
            while (recording.hasMoreEvents()) {
                var event = recording.readEvent();
                switch (event.getEventType().getName()) {
                    case "jdk.MethodTiming" -> {
                        var method = (RecordedMethod) event.getValue("method");
                        if (method.getDescriptor().equals(DECODE)) {
                            var name = method.getType().getName();
                            var calls = event.getLong("invocations");
                            first.merge(name, calls, Math::min);
                            last.merge(name, calls, Math::max);
                            events.merge(name, 1, Integer::sum);
                        }
                    }
                    case "jdk.FileRead" -> fileRead += Math.max(0, event.getLong("bytesRead"));
                    case "jdk.FileWrite" -> fileWritten += Math.max(0, event.getLong("bytesWritten"));
                    default -> {
                    }
                }
            }
        }
        var packets = 0L;
        for (var entry : last.entrySet()) {
            // a class the operation loaded has no value from before it
            packets += events.get(entry.getKey()) == 1 ? entry.getValue()
                    : entry.getValue() - first.get(entry.getKey());
        }
        return new Cost(allocated, packets, fileRead, fileWritten);
    }

    /** {@return the bytes all threads, ended ones included, have allocated since the JVM started} */
    public static long allocatedBytes() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getTotalThreadAllocatedBytes();
    }

    @Override
    public void close() {
        instrumentation.close();
    }
}

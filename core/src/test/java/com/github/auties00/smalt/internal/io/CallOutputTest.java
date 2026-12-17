package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * {@link CallOutput} under a writer that does everything one can: patches, stored copies, writes elsewhere, and a last
 * call that copies more than is gathered in memory.
 */
class CallOutputTest {
    private static final int BULK = 9 << 20;

    /**
     * Writes records of one byte value, counts them in its header, and copies media data behind them at the end.
     */
    private static final class Writer implements AutoCloseable {
        private final CallOutput output;

        private final long base;

        private final ByteArrayMediaSink elsewhere = MediaSink.memory();

        private final int bulk;

        private int records;

        private boolean finished;

        private Writer(MediaSink sink, int bulk) throws IOException {
            this.output = new CallOutput(sink);
            this.base = output.start();
            this.bulk = bulk;
        }

        private void write(int value) throws IOException, InterruptedException {
            output.begin();
            try {
                if (records == 0) {
                    output.write(new byte[8]);
                }
                var record = new byte[10 + value];
                Arrays.fill(record, (byte) value);
                output.write(record);
                // the caller may change the array afterwards
                Arrays.fill(record, (byte) -1);
                output.copy((from, target, length) -> {
                    Arrays.fill(target, 0, length, (byte) (from + value));
                    return Math.min(length, 3);
                }, 100, 7);
                output.step(() -> elsewhere.write(new byte[]{(byte) value}));
                records++;
                if (output.isSeekable()) {
                    var end = output.position();
                    output.position(base);
                    output.write(new byte[]{(byte) records});
                    output.position(end);
                }
            } finally {
                output.end();
            }
        }

        private void finish() throws IOException, InterruptedException {
            var records = this.records;
            output.finish(() -> {
                if (finished) {
                    throw new IllegalStateException("finished");
                }
                finished = true;
                output.write(new byte[]{1, 2, 3, 4});
                var here = output.position() - 4;
                output.write(new byte[]{5});
                output.copy((from, target, length) -> {
                    Arrays.fill(target, 0, length, (byte) (from >> 10));
                    return length;
                }, 0, bulk);
                output.write(new byte[]{6});
                if (output.isSeekable()) {
                    var end = output.position();
                    // within what is gathered, and before it
                    output.position(here + 1);
                    output.write(new byte[]{7, 7});
                    output.position(base + 1);
                    output.write(new byte[]{(byte) records});
                    output.position(base + 4);
                    output.write(new byte[]{8, 9});
                    output.position(end);
                }
            }, () -> finished = false);
        }

        @Override
        public void close() {
            finished = true;
            output.close();
        }
    }

    @ParameterizedTest(name = "a last copy of {0} bytes")
    @ValueSource(ints = {100, BULK})
    @DisplayName("every call has its whole effect or none")
    void atomic(int bulk) throws Exception {
        var calls = new ArrayList<Throwing.Consumer<Writer>>();
        for (var value = 1; value <= 4; value++) {
            var record = value;
            calls.add(writer -> writer.write(record));
        }
        var scenario = new InterruptedWriters.Scenario<Writer>(sink -> new Writer(sink, bulk), List.of(), calls,
                writer -> writer.write(50), Writer::finish, bulk == BULK, Set.of());
        InterruptedWriters.assertAtomic("copy of " + bulk, scenario, true);
        InterruptedWriters.assertAtomic("copy of " + bulk, scenario, false);
    }
}

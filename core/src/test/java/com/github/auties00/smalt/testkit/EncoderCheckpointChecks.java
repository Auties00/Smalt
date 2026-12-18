package com.github.auties00.smalt.testkit;

import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.track.Packet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Checks the internal checkpoint of an encoder (see {@link EncoderCheckpoints}), through which a writer takes an
 * interrupted finish back whole.
 *
 * <p>The checkpoint is taken after some input, with packets still queued. Finishing and polling everything, then
 * restoring and finishing again, must give the same packets and configuration; restoring once more and encoding
 * further input must give what an encoder that never finished gives.
 */
public final class EncoderCheckpointChecks {
    /**
     * Prevents instantiation.
     */
    private EncoderCheckpointChecks() {
        throw new AssertionError();
    }

    /**
     * Describes how to drive one kind of encoder.
     *
     * @param factory makes a new encoder, configured the same every time
     * @param before the input given before the checkpoint
     * @param more the input given after the checkpoint is restored
     * @param finish finishes the encoder
     * @param poll polls one packet, {@code null} when none is ready
     * @param config returns the codec configuration
     * @param <E> the type of the encoder
     */
    public record Driver<E>(Throwing.Supplier<E> factory, Throwing.Consumer<E> before, Throwing.Consumer<E> more,
                            Throwing.Consumer<E> finish, Throwing.Function<E, Packet> poll,
                            Function<E, Optional<byte[]>> config) {
    }

    /**
     * Asserts that the checkpoint of an encoder takes a finish and the polls after it back, more than once, and
     * that the encoder then goes on as if it had never finished.
     *
     * @param name the name of the case, for messages
     * @param driver drives the encoder
     * @param <E> the type of the encoder
     * @throws Throwable if driving the encoder fails
     */
    public static <E> void assertCheckpoint(String name, Driver<E> driver) throws Throwable {
        var encoder = driver.factory().get();
        driver.before().accept(encoder);
        var checkpoint = EncoderCheckpoints.checkpoint(encoder);
        assertNotNull(checkpoint, name + ": the encoder registers no checkpoint");

        var first = finishAndDrain(driver, encoder);
        checkpoint.restore();
        var second = finishAndDrain(driver, encoder);
        assertEquals(first, second, name + ": a finish after the restore differs from the first one");

        checkpoint.restore();
        driver.more().accept(encoder);
        var continued = finishAndDrain(driver, encoder);

        var reference = driver.factory().get();
        driver.before().accept(reference);
        driver.more().accept(reference);
        var expected = finishAndDrain(driver, reference);
        assertEquals(expected, continued, name + ": the encoder restored and fed more differs from one that never"
                + " finished");
    }

    /**
     * Finishes the encoder and describes every packet it then gives and its configuration.
     *
     * @param driver drives the encoder
     * @param encoder the encoder
     * @param <E> the type of the encoder
     * @return one line per packet, then the configuration
     * @throws Throwable if driving the encoder fails
     */
    private static <E> List<String> finishAndDrain(Driver<E> driver, E encoder) throws Throwable {
        var lines = new ArrayList<String>();
        drain(driver, encoder, lines);
        lines.add("finish");
        driver.finish().accept(encoder);
        drain(driver, encoder, lines);
        lines.add("config " + driver.config().apply(encoder).map(HexFormat.of()::formatHex).orElse("none"));
        return lines;
    }

    /**
     * Polls every ready packet.
     *
     * @param driver drives the encoder
     * @param encoder the encoder
     * @param lines receives one line per packet
     * @param <E> the type of the encoder
     * @throws Throwable if polling fails
     */
    private static <E> void drain(Driver<E> driver, E encoder, List<String> lines) throws Throwable {
        for (var packet = driver.poll().apply(encoder); packet != null; packet = driver.poll().apply(encoder)) {
            lines.add(packet.trackId() + " " + packet.pts() + " " + packet.dts() + " " + packet.duration() + " "
                    + packet.flags() + " " + packet.data().length + " " + Arrays.hashCode(packet.data()) + " "
                    + packet.sideData());
        }
    }
}

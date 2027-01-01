package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;

import java.util.Optional;

/**
 * The contract every fuzz target checks, and the record of the last run on each thread.
 *
 * <p>A fuzz target hands an arbitrary input to one Smalt entry point through {@link FuzzRun#step}. The only
 * exceptions the entry point may throw are a {@link com.github.auties00.smalt.exception.MediaException} (or, for a
 * parser of another channel, the family its run names) and an {@link java.io.IOException}, the
 * {@link java.io.EOFException} of a read past the end of the input; anything else
 * (an unchecked exception, an {@link Error} such as {@link OutOfMemoryError} or {@link StackOverflowError})
 * propagates out of the target and is a finding. Smalt reports bad input only through explicit validation and never
 * translates an internal failure into a {@code MediaException}, so a rejection whose cause is such a failure is a
 * finding too ({@link #check}).
 * The targets decode under {@link #LIMITS}, so a valid
 * input never needs more than a few hundred megabytes, and they cap the packets, frames and pages they
 * read, so that every input finishes in bounded time; the fuzzer's per-input timeout and the replay
 * tests' deadline turn a hang into a finding.
 *
 * <p>While fuzzing, a target that would decode the same input several ways runs only the ways
 * {@link FuzzRun#sampled} selects from a hash of the input, which keeps the cost of an input close to one
 * decode; a replay ({@link #thorough(boolean)}) runs every way.
 *
 * <p>The record of the last run ({@link #last()}) lets {@link FuzzRegressions} require that a seed named
 * {@code valid-*} is accepted by every step.
 */
public final class Fuzz {
    /**
     * The limits the targets decode under: 8192 pixels per side, 1 megapixel, 32 frames, 16 channels and
     * 64 MiB per allocation.
     */
    public static final MediaLimits LIMITS = MediaLimits.builder()
            .maxDimension(8192)
            .maxPixels(1L << 20)
            .maxFrames(32)
            .maxChannels(16)
            .maxBytes(64L << 20)
            .build();

    /**
     * The limits the targets of containers read under: {@link #LIMITS}, but 16384 frames. The MP4 demuxer counts the
     * samples of a file against the frame limit, so that 32 refuse all but the shortest files; 16384 are five minutes
     * of AAC, or nine of video at 30 frames a second.
     */
    public static final MediaLimits FILE_LIMITS = LIMITS.toBuilder().maxFrames(1 << 14).build();

    /** The most packets a target reads from a demuxer or hands to a decoder. */
    public static final int MAX_PACKETS = 1024;

    /** The largest picture, in pixels, a target converts to RGBA to check the decoder output. */
    public static final long MAX_CONVERTED_PIXELS = 1L << 20;

    private static final ThreadLocal<FuzzRun> LAST = new ThreadLocal<>();

    private static final ThreadLocal<Boolean> THOROUGH = ThreadLocal.withInitial(() -> false);

    private static final ThreadLocal<java.util.List<Throwable>> FOUND = new ThreadLocal<>();

    private static final ThreadLocal<Long> PLACE = new ThreadLocal<>();

    private Fuzz() {
        throw new AssertionError();
    }

    /**
     * Starts the run of a target on the calling thread.
     *
     * @param target the name of the target, for messages
     * @return the run, which also becomes {@link #last()}
     */
    public static FuzzRun start(String target) {
        return start(target, MediaException.class);
    }

    /**
     * Starts the run of a target whose entry point reports bad input with another family of failures than
     * {@link MediaException}.
     *
     * @param target the name of the target, for messages
     * @param family the failures a step may be rejected with
     * @return the run, which also becomes {@link #last()}
     */
    public static FuzzRun start(String target, Class<? extends Exception> family) {
        var run = new FuzzRun(target, family, THOROUGH.get(), FOUND.get(), PLACE.get());
        LAST.set(run);
        return run;
    }

    /**
     * Returns the last run started on the calling thread.
     *
     * @return the run, or empty when no target ran on this thread
     */
    public static Optional<FuzzRun> last() {
        return Optional.ofNullable(LAST.get());
    }

    /**
     * Sets whether the runs started on the calling thread run every sampled step.
     *
     * @param thorough {@code true} to run every step, as a replay does; {@code false}, the default, to sample
     */
    public static void thorough(boolean thorough) {
        THOROUGH.set(thorough);
    }

    /** A target that a check runs. */
    @FunctionalInterface
    public interface Target {
        /** {@return the run of the target} */
        FuzzRun run() throws Exception;
    }

    /**
     * Runs a target with every sampled step, and goes on after a step that fails, so that one failure hides no other.
     *
     * @param target the target
     * @param found takes what the steps threw; what is thrown outside a step ends the run and comes last
     * @return the run, or {@code null} if it ended early
     */
    public static FuzzRun all(Target target, java.util.List<Throwable> found) throws InterruptedException {
        return all(target, found, null);
    }

    /**
     * The same, with the seeks to any place at one that the caller chooses and not the bytes of the input.
     *
     * @param target the target
     * @param found takes what the steps threw
     * @param place evenly distributed bits that choose the place
     * @return the run, or {@code null} if it ended early
     */
    public static FuzzRun all(Target target, java.util.List<Throwable> found, long place) throws InterruptedException {
        return all(target, found, (Long) place);
    }

    private static FuzzRun all(Target target, java.util.List<Throwable> found, Long place) throws InterruptedException {
        var before = THOROUGH.get();
        THOROUGH.set(true);
        FOUND.set(found);
        PLACE.set(place);
        try {
            return target.run();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Throwable thrown) {
            found.add(thrown);
            return null;
        } finally {
            FOUND.remove();
            PLACE.remove();
            THOROUGH.set(before);
        }
    }

    /**
     * Fails when a rejection only reports an internal failure of the entry point that threw it.
     *
     * <p>Smalt never catches a runtime exception or an {@link Error} to report it as a media failure; the only
     * catches of JDK exceptions are narrow ones at the statement that raises them. For a fuzz target a rejection
     * is a finding when its cause chain holds a failure no check of the input throws: an {@link Error}, an
     * {@link IndexOutOfBoundsException}, a {@link NegativeArraySizeException}, a {@link NullPointerException}, a
     * {@link ClassCastException}, an {@link ArrayStoreException}, a buffer underflow or overflow, a
     * {@link java.util.NoSuchElementException}, a {@link java.util.ConcurrentModificationException}, an
     * {@link UnsupportedOperationException} or a division by zero.
     *
     * @param step the target and step, for the message
     * @param exception the exception the step threw
     * @throws AssertionError if the exception hides an internal failure
     */
    public static void check(String step, Exception exception) {
        var depth = 0;
        for (var cause = exception.getCause(); cause != null && depth < 16; cause = cause.getCause(), depth++) {
            if (internalFailure(cause)) {
                throw new AssertionError(step + " hid an internal failure in " + exception, exception);
            }
        }
    }

    private static boolean internalFailure(Throwable cause) {
        return cause instanceof Error
                || cause instanceof IndexOutOfBoundsException
                || cause instanceof NegativeArraySizeException
                || cause instanceof NullPointerException
                || cause instanceof ClassCastException
                || cause instanceof ArrayStoreException
                || cause instanceof java.nio.BufferUnderflowException
                || cause instanceof java.nio.BufferOverflowException
                || cause instanceof java.util.NoSuchElementException
                || cause instanceof java.util.ConcurrentModificationException
                || cause instanceof UnsupportedOperationException
                || cause instanceof ArithmeticException && "/ by zero".equals(cause.getMessage());
    }

    /**
     * Forgets the last run of the calling thread.
     */
    public static void clear() {
        LAST.remove();
    }
}

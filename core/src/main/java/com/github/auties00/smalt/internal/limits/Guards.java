package com.github.auties00.smalt.internal.limits;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.region.RegionOutsideImageException;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * Runs the body of a public decoder entry point and translates the runtime exceptions that escape it into the
 * {@link MediaException.Malformed} the entry point documents.
 *
 * <p>Decoders read untrusted input, so a runtime failure of their body is reported as the input's fault:
 * <ul>
 *   <li>a {@link MediaException} passes through unchanged, and so does the {@link IllegalArgumentException}
 *       of a decoding region outside the image ({@link RegionOutsideImageException});</li>
 *   <li>any other {@link RuntimeException} becomes {@link MediaException.Malformed} with the
 *       failure as its cause.</li>
 * </ul>
 * An {@link Error} is never translated: memory is bounded by the {@link com.github.auties00.smalt.MediaLimits}
 * checks that run before each allocation an input sizes, and recursion by explicit depth counters.
 *
 * <p>Messages name the input with the {@code what} argument, a noun phrase such as {@code "JPEG stream"}:
 * {@snippet :
 * corrupt JPEG stream
 * }
 * This class is thread-safe.
 */
public final class Guards {
    /**
     * Prevents instantiation.
     */
    private Guards() {
        throw new AssertionError();
    }

    /**
     * Runs a decoding body under the decoder policy.
     *
     * @param what the input, a noun phrase for messages
     * @param body the work to run
     * @param <T> the result type
     * @return the result of {@code body}
     * @throws MediaException.Malformed if {@code body} throws a runtime exception that is not a
     * {@link MediaException}
     */
    public static <T> T malformed(String what, Supplier<T> body) {
        try {
            return body.get();
        } catch (MediaException | RegionOutsideImageException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("corrupt " + what, exception);
        }
    }

    /**
     * Runs a decoding body under the decoder policy, except that an
     * {@link IllegalArgumentException} passes through unchanged, for entry points whose body
     * validates caller arguments that only the input makes checkable.
     *
     * @param what the input, a noun phrase for messages
     * @param body the work to run
     * @param <T> the result type
     * @return the result of {@code body}
     * @throws IllegalArgumentException if {@code body} throws it
     * @throws MediaException.Malformed if {@code body} throws a runtime exception that is neither
     * a {@link MediaException} nor an {@link IllegalArgumentException}
     */
    public static <T> T malformedExceptArguments(String what, Supplier<T> body) {
        try {
            return body.get();
        } catch (MediaException | IllegalArgumentException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("corrupt " + what, exception);
        }
    }

    /**
     * Runs a decoding body that reads a source under the decoder policy: as
     * {@link #malformed(String, Supplier)} does, while the {@link IOException} and {@link InterruptedException} of
     * the source pass through unchanged.
     *
     * @param what the input, a noun phrase for messages
     * @param body the work to run
     * @param <T> the result type
     * @return the result of {@code body}
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if {@code body} throws a runtime exception that is not a
     * {@link MediaException}
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static <T> T reading(String what, IoSupplier<T> body) throws IOException, InterruptedException {
        try {
            return body.get();
        } catch (MediaException | RegionOutsideImageException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("corrupt " + what, exception);
        }
    }

    /**
     * Runs a decoding body that reads a source under the decoder policy, except that an
     * {@link IllegalArgumentException} passes through unchanged: as
     * {@link #malformedExceptArguments(String, Supplier)} does, while the {@link IOException} and
     * {@link InterruptedException} of the source pass through unchanged.
     *
     * @param what the input, a noun phrase for messages
     * @param body the work to run
     * @param <T> the result type
     * @return the result of {@code body}
     * @throws IllegalArgumentException if {@code body} throws it
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if {@code body} throws a runtime exception that is neither
     * a {@link MediaException} nor an {@link IllegalArgumentException}
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static <T> T readingExceptArguments(String what, IoSupplier<T> body) throws IOException, InterruptedException {
        try {
            return body.get();
        } catch (MediaException | IllegalArgumentException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new MediaException.Malformed("corrupt " + what, exception);
        }
    }


    /**
     * Translates a runtime failure under the decoder policy, for entry points that catch it
     * themselves, such as inside a {@code try}-with-resources block.
     *
     * @param what the input, a noun phrase for messages
     * @param failure the caught failure
     * @return {@code failure} itself when it is a {@link MediaException}, otherwise a
     * {@link MediaException.Malformed} caused by it
     */
    public static MediaException translate(String what, RuntimeException failure) {
        if (failure instanceof MediaException media) {
            return media;
        }
        return new MediaException.Malformed("corrupt " + what, failure);
    }
}

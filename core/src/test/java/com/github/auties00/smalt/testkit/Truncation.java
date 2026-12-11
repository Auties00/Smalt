package com.github.auties00.smalt.testkit;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.Assertions;

import java.io.EOFException;

/**
 * Asserts how a parser rejects a truncated input: with {@link MediaException.Malformed} where the bytes it holds are
 * inconsistent, or with {@link EOFException} where a read reaches the end of the source; both are rejections, and
 * anything else fails the test.
 */
public final class Truncation {
    private Truncation() {
        throw new AssertionError();
    }

    /**
     * Asserts that an action rejects its truncated input.
     *
     * @param action reads the truncated input
     * @param message describes the input, for the failure message
     * @return the rejection
     */
    public static Exception assertRejected(Throwing.Runnable action, String message) {
        try {
            action.run();
        } catch (MediaException.Malformed | EOFException expected) {
            return expected;
        } catch (Throwable unexpected) {
            throw new AssertionError(message + ": expected MediaException.Malformed or EOFException, got "
                    + unexpected, unexpected);
        }
        return Assertions.fail(message + ": expected MediaException.Malformed or EOFException, but nothing was thrown");
    }
}

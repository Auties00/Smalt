package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.testkit.Throwing;
import org.opentest4j.AssertionFailedError;

/**
 * Checks the rule every Smalt reader keeps: once one of its calls ended with {@link InterruptedException}, every later
 * call that reads or seeks throws {@link IllegalStateException}.
 */
public final class InterruptedReaders {
    private InterruptedReaders() {
        throw new AssertionError();
    }

    /**
     * Interrupts a call of a reader and checks that the reader is unusable afterwards.
     *
     * @param behavior what is interrupted, for the failure message
     * @param arm makes a later unit of work of the reader see an interrupt: an armed
     * {@linkplain SimulatedSource#interruptNextRead() source} or the interrupt status of the thread
     * @param call the call to interrupt, repeated until it throws or returns {@code null}
     * @param later the calls that must be refused afterwards
     * @return {@code true} if a call was interrupted, {@code false} if the reader finished without one, having read
     * everything before
     */
    public static boolean check(String behavior, Throwing.Runnable arm, Throwing.Supplier<?> call,
                                Throwing.Runnable... later) throws Exception {
        arm.run();
        try {
            while (call.get() != null) {
                // goes on to the unit of work that sees the interrupt
            }
            return false;
        } catch (InterruptedException expected) {
            if (Thread.currentThread().isInterrupted()) {
                throw new AssertionFailedError(behavior + ": the interrupt status is set after the throw");
            }
        } finally {
            // an interrupt no call saw
            Thread.interrupted();
        }
        for (var index = 0; index < later.length; index++) {
            try {
                later[index].run();
            } catch (IllegalStateException expected) {
                continue;
            }
            throw new AssertionFailedError(behavior + ": call " + index + " after the interrupted one went on instead of"
                    + " throwing IllegalStateException");
        }
        return true;
    }
}

package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.lang.foreign.MemorySegment;

/**
 * Tells whether the JVM lets this module call the restricted methods of the Foreign Function and Memory API, which
 * every backend needs.
 *
 * <p>The answer is found once, by calling a restricted method that has no other effect: a JVM run with
 * {@code --illegal-native-access=deny} refuses it unless the module is granted native access, and any other JVM
 * runs it, at most warning once.
 */
public final class NativeAccess {
    /**
     * Whether the JVM refuses this module's restricted method calls.
     */
    private static final boolean DENIED = probe();

    /**
     * Prevents instantiation.
     */
    private NativeAccess() {
        throw new AssertionError();
    }

    /**
     * {@return whether the JVM refuses this module's restricted method calls}
     */
    public static boolean denied() {
        return DENIED;
    }

    /**
     * Returns the failure of an operation that needs native access, which the JVM denies.
     *
     * @param feature the short name of the feature
     * @return the exception, whose message names the launch flag that grants the access
     */
    public static CaptureException.Unsupported unsupported(String feature) {
        return new CaptureException.Unsupported(feature, "the JVM denies native access to "
                + NativeAccess.class.getModule() + ": launch it with --enable-native-access="
                + (NativeAccess.class.getModule().isNamed() ? NativeAccess.class.getModule().getName() : "ALL-UNNAMED"));
    }

    /**
     * Calls a restricted method that does nothing else.
     *
     * @return whether the call was refused
     */
    private static boolean probe() {
        try {
            MemorySegment.NULL.reinterpret(0);
            return false;
        } catch (IllegalCallerException denied) {
            return true;
        }
    }
}

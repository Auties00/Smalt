package com.github.auties00.smalt.harness.structured;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.BitSet;
import java.util.Set;

/**
 * Tells whether an input reached code no earlier one of this JVM reached, from the counters of Jazzer. libFuzzer decides
 * that only after the target has returned, too late to ask an outside tool about the input.
 */
final class NewCode {
    private static final MethodHandle COVERED = covered();

    private static final BitSet SEEN = new BitSet();

    private NewCode() {
        throw new AssertionError();
    }

    private static MethodHandle covered() {
        try {
            // on the boot class path once Jazzer's agent runs, and absent from a plain JVM
            var type = Class.forName("com.code_intelligence.jazzer.runtime.CoverageMap", true, null);
            return MethodHandles.publicLookup().findStatic(type, "getCoveredIds", MethodType.methodType(Set.class));
        } catch (ReflectiveOperationException absent) {
            return null;
        }
    }

    /** {@return whether Jazzer counts what is reached} */
    static boolean counted() {
        return COVERED != null;
    }

    /** {@return whether the input that is running reached something new, which is then no longer new} */
    static boolean reached() {
        if (COVERED == null) {
            return false;
        }
        var found = false;
        try {
            for (var id : (Set<?>) COVERED.invoke()) {
                var index = (Integer) id;
                found |= !SEEN.get(index);
                SEEN.set(index);
            }
        } catch (Throwable broken) {
            throw new AssertionError("Jazzer's coverage map changed", broken);
        }
        return found;
    }
}

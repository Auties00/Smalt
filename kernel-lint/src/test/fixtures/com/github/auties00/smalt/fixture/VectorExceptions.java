package com.github.auties00.smalt.fixture;

import com.github.auties00.smalt.internal.simd.KernelSetup;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

// Fixture of the kernel-handler and kernel-throw rules: a kernel neither catches nor throws.
final class VectorExceptions {
    static final VectorSpecies<Integer> S = IntVector.SPECIES_128;
    @SuppressWarnings("unchecked")
    static final Class<IntVector> INTS = (Class<IntVector>) S.vectorType();

    private VectorExceptions() {
        throw new AssertionError();
    }

    static void add(int[] a) {
        for (var i = 0; i + S.length() <= a.length; i += S.length()) {
            var x = INTS.cast(IntVector.fromArray(S, a, i));
            x.lanewise(VectorOperators.ADD, x).intoArray(a, i);
        }
    }

    static void guarded(int[] a, int length) {
        if (length > a.length) {
            throw new IllegalArgumentException("length"); // expect: kernel-throw
        }
        add(a);
    }

    static int caught(int[] a) {
        try {
            add(a); // expect: kernel-handler
            return 0;
        } catch (IndexOutOfBoundsException exception) {
            return -1;
        }
    }

    static int selected(int mode, int[] a) {
        return switch (mode) {
            case 0 -> a[0];
            case 1 -> a[1];
            default -> throw new IllegalStateException(); // expect: kernel-throw
        };
    }

    @KernelSetup("builds a table once")
    static int[] table(int size) {
        if (size < 0) {
            throw new IllegalArgumentException("size");
        }
        try {
            return new int[size];
        } catch (OutOfMemoryError error) {
            return new int[0];
        }
    }
}

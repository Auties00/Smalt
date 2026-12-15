package com.github.auties00.smalt.internal.simd;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

// Fixture copy of smalt-core's KernelSetup, so the fixtures compile without the library.
@Retention(RetentionPolicy.CLASS)
public @interface KernelSetup {
    String value();
}

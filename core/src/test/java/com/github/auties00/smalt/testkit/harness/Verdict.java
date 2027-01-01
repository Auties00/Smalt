package com.github.auties00.smalt.testkit.harness;

import java.util.Locale;

/** The outcome of one case of a check. */
public enum Verdict {
    /** Every rule holds. */
    PASS,
    /** A rule does not hold, and no listed difference covers it. */
    FAIL,
    /** Every rule that does not hold is covered by a listed difference. */
    DIFFERENCE,
    /** The case could not run here, for the reason of its {@link com.github.auties00.smalt.testkit.Skip} id. */
    SKIP,
    /** The case ended with an exception, or judged nothing: an outside tool failed, or the case is broken. */
    ERROR;

    /** {@return the name in the report} */
    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}

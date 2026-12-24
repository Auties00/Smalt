package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.harness.CaseRun;

/** The rule of camera controls: a change that does not throw has happened. */
public final class ControlRules {
    private ControlRules() {
        throw new AssertionError();
    }

    /** Skips the case unless it runs on a CI machine that lets its cameras be changed. */
    public static void requireChangeable() {
        LiveAudio.requireChangeable();
    }

    /**
     * Sets every control that has a range to another value, states the rule for each, and puts the old value back.
     *
     * @param run the case
     * @param camera the name of the camera
     * @param controls its controls
     */
    public static void takenOrRefused(CaseRun run, String camera, CameraControls controls) throws CaptureException {
        for (var capability : controls.capabilities()) {
            if (capability.range().isEmpty()) {
                continue;
            }
            var control = capability.control();
            var range = capability.range().get();
            var old = controls.get(control);
            var value = old.value().orElse(range.maximum()) == range.minimum() ? range.maximum() : range.minimum();
            var refused = false;
            try {
                controls.set(control, value);
            } catch (CaptureException refusal) {
                refused = true;
            }
            var now = controls.get(control).value().orElse(Long.MIN_VALUE);
            run.expect("taken-or-refused", refused || now == value, camera + ": " + control + " took " + value
                    + " without an exception and is " + now);
            if (!refused && old.value().isPresent()) {
                if (old.automatic()) {
                    controls.setAutomatic(control, true);
                } else {
                    controls.set(control, old.value().getAsLong());
                }
            }
        }
    }
}

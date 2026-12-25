package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.util.OptionalLong;

/** The rule of camera controls: a change that does not throw has happened. */
public final class ControlRules {
    private ControlRules() {
        throw new AssertionError();
    }

    /** Skips the case unless it runs on a CI machine that lets its cameras be changed. */
    public static void requireChangeable() {
        LiveAudio.requireChangeable();
    }

    /** Reads a control past the session, on the device itself. */
    public interface Device {
        /** {@return its value, or empty where the device has none} */
        OptionalLong value(CameraControl control) throws CaptureException;
    }

    /**
     * Sets every control that has a range to another value, states the rule for each, and puts the old value back.
     *
     * @param run the case
     * @param camera the name of the camera
     * @param controls its controls
     */
    public static void takenOrRefused(CaseRun run, String camera, CameraControls controls) throws CaptureException {
        takenOrRefused(run, camera, controls, control -> controls.get(control).value());
    }

    /**
     * Does the same with another reader than the controls themselves.
     *
     * @param run the case
     * @param camera the name of the camera
     * @param controls its controls
     * @param device reads the values that were set
     */
    public static void takenOrRefused(CaseRun run, String camera, CameraControls controls, Device device) throws CaptureException {
        for (var capability : controls.capabilities()) {
            if (capability.range().isEmpty()) {
                continue;
            }
            var control = capability.control();
            var range = capability.range().get();
            var old = device.value(control);
            var automatic = false;
            try {
                automatic = controls.get(control).automatic();
            } catch (CaptureException unread) {
                // said, not hidden: the caller learns that the value cannot be read
                run.measure("unread " + camera + " " + control, unread.getMessage());
            }
            var value = old.orElse(range.maximum()) == range.minimum() ? range.maximum() : range.minimum();
            var refused = false;
            try {
                controls.set(control, value);
            } catch (CaptureException refusal) {
                refused = true;
            }
            var now = device.value(control).orElse(Long.MIN_VALUE);
            run.expect("taken-or-refused", refused || now == value, camera + ": " + control + " took " + value
                    + " without an exception and is " + now);
            if (!refused && old.isPresent()) {
                if (automatic) {
                    controls.setAutomatic(control, true);
                } else {
                    controls.set(control, old.getAsLong());
                }
            }
        }
    }
}

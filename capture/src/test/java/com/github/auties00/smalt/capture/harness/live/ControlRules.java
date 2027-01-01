package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.LockSupport;

/** The rule of camera controls: a change that does not throw has happened. */
public final class ControlRules {
    /** How long a value that was set is watched: the camera changes its own once a second. */
    public static final Duration WATCHED = Duration.ofMillis(2600);

    private ControlRules() {
        throw new AssertionError();
    }

    /** Skips the case unless it runs on a CI machine that lets its cameras be changed. */
    public static void requireChangeable() {
        LiveAudio.requireChangeable();
    }

    /** Reads a control past the session, on the device itself. */
    public interface Device {
        /** {@return its value, or empty where the device has none, and whether the camera sets it by itself} */
        CameraControls.State state(CameraControl control) throws CaptureException;
    }

    /**
     * Sets every control that has a range to other values, states the rule for each, and puts the old value back.
     *
     * @param run the case
     * @param camera the name of the camera
     * @param controls its controls
     */
    public static void takenOrRefused(CaseRun run, String camera, CameraControls controls) throws CaptureException {
        takenOrRefused(run, camera, controls, controls::get, WATCHED);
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
        takenOrRefused(run, camera, controls, device, WATCHED);
    }

    /**
     * Does the same for a camera that is known to change nothing later.
     *
     * @param watched how long a value is watched
     */
    public static void takenOrRefused(CaseRun run, String camera, CameraControls controls, Device device, Duration watched)
            throws CaptureException {
        for (var capability : controls.capabilities()) {
            if (capability.range().isEmpty()) {
                continue;
            }
            var control = capability.control();
            var range = capability.range().get();
            var old = device.state(control);
            var automatic = old.automatic();
            try {
                automatic |= controls.get(control).automatic();
            } catch (CaptureException unread) {
                // said, not hidden: the caller learns that the value cannot be read
                run.measure("unread " + camera + " " + control, unread.getMessage());
            }
            var least = range.values().isEmpty() ? range.minimum() : range.values().getFirst();
            var most = range.values().isEmpty() ? range.maximum() : range.values().getLast();
            var values = old.value().orElse(most) == least ? List.of(most, least) : List.of(least, most);
            for (var value : values) {
                set(run, camera, controls, device, control, value, "", watched);
            }
            if (capability.automatic()) {
                // a value that is set ends the automatic mode, which would go on to change it
                try {
                    controls.setAutomatic(control, true);
                } catch (CaptureException refusal) {
                    run.measure("refused " + camera + " " + control, refusal.getMessage());
                    continue;
                }
                run.expect("automatic", device.state(control).automatic(), camera + ": " + control + " is not set by the"
                        + " camera itself after it was asked to be");
                set(run, camera, controls, device, control, values.getFirst(), " in its automatic mode", watched);
                // also the value that the camera has just then, at which nothing moves
                controls.setAutomatic(control, true);
                var present = device.state(control).value().orElse(least);
                set(run, camera, controls, device, control, present < least || present > most ? most : present,
                        ", which it had, in its automatic mode", watched);
                controls.setAutomatic(control, true);
                controls.setAutomatic(control, false);
                run.expect("manual", !device.state(control).automatic(), camera + ": " + control + " is set by the camera"
                        + " itself after that was switched off");
            }
            if (automatic && capability.automatic()) {
                controls.setAutomatic(control, true);
            } else if (old.value().isPresent()) {
                try {
                    controls.set(control, old.value().getAsLong());
                } catch (CaptureException refusal) {
                    run.measure("refused " + camera + " " + control, refusal.getMessage());
                }
            }
        }
    }

    /**
     * Sets a value and states that it was taken, and stays. The gain of the test cameras of Linux counts seconds while their
     * automatic mode is on, and is a normal control without it (the kernel's documentation of vivid): a value that goes on
     * to change is no clock of the driver, but a change that did not end the automatic mode.
     */
    private static void set(CaseRun run, String camera, CameraControls controls, Device device, CameraControl control, long value,
                            String when, Duration watched) throws CaptureException {
        var before = others(controls, device, control);
        try {
            controls.set(control, value);
        } catch (CaptureException refusal) {
            run.expect("taken-or-refused", true, "");
            return;
        }
        var now = device.state(control);
        run.expect("taken-or-refused", now.value().orElse(Long.MIN_VALUE) == value, camera + ": " + control + " took " + value + when
                + " without an exception and is " + now.value().orElse(Long.MIN_VALUE));
        run.expect("manual", !now.automatic(), camera + ": " + control + " took " + value + when
                + ", and the camera still sets it by itself");
        var after = others(controls, device, control);
        run.expect("others", before.equals(after), camera + ": " + control + " took " + value + when + ", and of the others "
                + before + " became " + after);
        for (var end = System.nanoTime() + watched.toNanos(); System.nanoTime() < end; ) {
            LockSupport.parkNanos(50_000_000);
            var later = device.state(control).value().orElse(Long.MIN_VALUE);
            if (later != value && now.value().orElse(Long.MIN_VALUE) == value) {
                run.expect("stays", false, camera + ": " + control + " took " + value + when + " and is " + later
                        + " a moment later");
                return;
            }
        }
        run.expect("stays", true, "");
    }

    /** Returns the values of all controls but one, and the modes of those the camera sets by itself, whose values move. */
    private static Map<CameraControl, String> others(CameraControls controls, Device device, CameraControl but) throws CaptureException {
        var values = new TreeMap<CameraControl, String>();
        for (var capability : controls.capabilities()) {
            if (capability.control() != but) {
                try {
                    var state = device.state(capability.control());
                    values.put(capability.control(), state.automatic() ? "automatic" : state.value().toString());
                } catch (CaptureException unread) {
                    values.put(capability.control(), "unread");
                }
            }
        }
        return values;
    }
}

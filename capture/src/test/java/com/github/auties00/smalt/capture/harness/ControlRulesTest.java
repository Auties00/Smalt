package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.harness.live.ControlRules;
import com.github.auties00.smalt.testkit.harness.Rules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tries the rule of camera controls on cameras that are right, that ignore a change, and that go on to set it by themselves. */
@DisplayName("Camera controls: a value that is set is taken, ends the automatic mode and stays")
class ControlRulesTest {
    /** A camera with one control; each fault is one of a driver or of what calls it. */
    private static final class Camera implements CameraControls {
        private final List<String> faults;
        private final long start = System.nanoTime();
        private long value = 100;
        private long hue = 5;
        private long set;
        /** What the automatic mode has settled on. */
        private long settled = 100;
        private boolean automatic = true;

        private Camera(String... faults) {
            this.faults = List.of(faults);
        }

        @Override
        public List<Capability> capabilities() {
            var gain = new Capability(CameraControl.GAIN, Optional.of(new Range(0, 255, 1, 100, List.of())), true);
            return faults.contains("drags") ? List.of(gain, new Capability(CameraControl.HUE, Optional.of(new Range(0, 9, 1, 5, List.of())),
                    false)) : List.of(gain);
        }

        @Override
        public State get(CameraControl control) {
            if (control == CameraControl.HUE) {
                return new State(OptionalLong.of(hue), false);
            }
            if (faults.contains("falls-back") && !automatic && System.nanoTime() - set > 1_600_000_000) {
                value = 100;
            }
            var seconds = (System.nanoTime() - start) / 1_000_000_000;
            return new State(OptionalLong.of(faults.contains("settles") ? automatic ? settled : value
                    : automatic || faults.contains("counts") ? 7 + seconds : value), automatic && !faults.contains("hides"));
        }

        /** Returns what the device itself says, whatever the controls do. */
        private State device() {
            return new State(get(CameraControl.GAIN).value(), automatic);
        }

        @Override
        public void set(CameraControl control, long value) {
            if (control == CameraControl.HUE) {
                hue = value;
                return;
            }
            hue = faults.contains("drags") ? (hue + 1) % 10 : hue;
            set = System.nanoTime();
            automatic &= faults.contains("stays-automatic") || faults.contains("same-stays") && automatic && value == settled;
            settled = faults.contains("settles-there") ? value : settled;
            this.value = faults.contains("ignores") ? 100 : faults.contains("one-off") ? value + 1
                    : faults.contains("only-least") ? 0 : value;
        }

        @Override
        public void setAutomatic(CameraControl control, boolean automatic) {
            this.automatic = automatic && !faults.contains("never-automatic") || this.automatic && faults.contains("always-automatic");
        }
    }

    private static Set<String> broken(String... faults) throws Exception {
        var run = Rules.start("control", "planted", true);
        var camera = new Camera(faults);
        ControlRules.takenOrRefused(run, "camera", camera, control -> control == CameraControl.GAIN ? camera.device() : camera.get(control),
                List.of(faults).contains("falls-back") ? ControlRules.WATCHED : Duration.ofMillis(1300));
        return Rules.broken(run).stream().map(Rules.Broken::rule).collect(java.util.stream.Collectors.toSet());
    }

    @Test
    @DisplayName("each fault is named, and a camera that is right has none")
    void faults() throws Exception {
        assertEquals(Set.of(), broken());
        for (var fault : List.of("ignores", "one-off", "only-least", "counts", "stays-automatic", "never-automatic", "always-automatic")) {
            assertNotEquals(Set.of(), broken(fault), fault);
        }
        // one that changes another control too, and one whose value falls back after a while
        assertEquals(Set.of("others"), broken("drags"));
        assertEquals(Set.of("stays"), broken("falls-back"));
        assertTrue(broken("stays-automatic").stream().anyMatch(rule -> rule.contains("manual")));
        // also when the controls do not say that it still does
        assertNotEquals(Set.of(), broken("stays-automatic", "hides"));
        // and when the value does not move: the camera settles on the one that was set, or had it before
        assertEquals(Set.of(), broken("settles"));
        assertEquals(Set.of("manual"), broken("settles", "settles-there", "stays-automatic"));
        assertEquals(Set.of("manual"), broken("settles", "settles-there", "stays-automatic", "hides"));
        assertEquals(Set.of("manual"), broken("settles", "same-stays"));
    }
}

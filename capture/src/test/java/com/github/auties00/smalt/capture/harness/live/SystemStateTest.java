package com.github.auties00.smalt.capture.harness.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which controls of a camera a session must leave as they were: lines of {@code v4l2-ctl} from the driver vivid. */
class SystemStateTest {
    private static final String BRIGHTNESS = "  brightness 0x00980900 (int)    : min=0 max=255 step=1 default=128 value=128 flags=slider\n"
            + "  alpha 0x0098f900 (int)    : min=0 max=255 step=1 default=0 value=7\n"
            + "  seconds 0x0098f901 (int)    : min=0 max=255 step=1 default=0 value=9 flags=read-only, volatile\n";

    private static String gain(int automatic, int gain, String flags) {
        return BRIGHTNESS + "  gain_automatic 0x00980912 (bool)   : default=1 value=" + automatic + " flags=update, 0x00001000\n"
                + "  gain 0x00980913 (int)    : min=0 max=255 step=1 default=100 value=" + gain + " flags=" + flags + "\n";
    }

    @Test
    @DisplayName("a gain that the camera sets by itself has no value; one that a session left in manual mode differs")
    void automatic() {
        var before = SystemState.controls(gain(1, 106, "inactive, volatile, 0x00001000"));
        assertEquals(Map.of("brightness", "value=128", "alpha", "value=7", "gain_automatic", "value=1", "gain", "automatic"),
                before);
        assertEquals(before, SystemState.controls(gain(1, 142, "inactive, volatile, 0x00001000")));
        assertEquals(Map.of("brightness", "value=128", "alpha", "value=7", "gain_automatic", "value=0", "gain", "value=142"),
                SystemState.controls(gain(0, 142, "0x00001000")));
        // volatile alone is a control that somebody has set
        assertEquals("value=142", SystemState.controls(gain(0, 142, "volatile")).get("gain"));
    }
}

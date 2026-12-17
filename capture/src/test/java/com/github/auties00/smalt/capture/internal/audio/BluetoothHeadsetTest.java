package com.github.auties00.smalt.capture.internal.audio;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Bluetooth headset")
class BluetoothHeadsetTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    @DisplayName("reads an address as Linux and macOS write it, and nothing else")
    void address() {
        assertEquals("02:00:5E:10:00:0A", BluetoothHeadset.address("02:00:5e:10:00:0a"));
        assertEquals("02:00:5E:10:00:0A", BluetoothHeadset.address("02-00-5E-10-00-0A:output"));
        assertEquals("02:00:5E:10:00:0A", BluetoothHeadset.address("02_00_5E_10_00_0A"));
        for (var text : new String[]{null, "", "front:0", "Headphones", "02:00:5E:10:00", "02:00:5E:10:00:0A:0B", "02:00-5E:10:00:0A",
                "00:00:00:00:00:00", "BlackHole2ch_UID"}) {
            assertNull(BluetoothHeadset.address(text), text);
        }
    }

    @Test
    @DisplayName("every switch has its own time, but a headset that keeps losing its output right away does not")
    void timeout() {
        var headset = new BluetoothHeadset();
        var start = Long.MAX_VALUE - SECOND; // the clock may wrap around
        headset.lost(start);
        assertFalse(headset.expired(start + 4 * SECOND));
        assertTrue(headset.expired(start + 5 * SECOND));
        headset.playing(start + 2 * SECOND);
        headset.lost(start + 2 * SECOND + SECOND / 2);
        assertTrue(headset.expired(start + 5 * SECOND), "the output did not settle");
        headset.playing(start + 4 * SECOND);
        headset.lost(start + 10 * SECOND);
        assertFalse(headset.expired(start + 14 * SECOND));
        assertTrue(headset.expired(start + 15 * SECOND));
    }
}

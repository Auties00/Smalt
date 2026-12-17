package com.github.auties00.smalt.capture.internal.macos;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Bluetooth headsets of CoreAudio")
class CoreAudioHeadsetTest {
    @Test
    @DisplayName("a headset is identified by the address its devices' UIDs are made of, or by the whole UID without one")
    void identity() {
        assertEquals("02:00:5E:10:00:01", CoreAudioDevices.identity("02-00-5E-10-00-01:output"));
        assertEquals("02:00:5E:10:00:01", CoreAudioDevices.identity("02-00-5e-10-00-01"));
        assertEquals("A1B2C3D4:output", CoreAudioDevices.identity("A1B2C3D4:output"));
    }
}

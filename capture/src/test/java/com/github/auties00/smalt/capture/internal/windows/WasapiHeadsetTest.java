package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.internal.windows.WasapiHeadset.Endpoint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Chooses among endpoints with the buses and containers Windows gives those of Bluetooth headsets, built-in and virtual
 * devices; the containers are made up.
 */
@DisplayName("endpoints of a Bluetooth headset on Windows")
class WasapiHeadsetTest {
    private static final String HEADSET = "0a1b2c3d4e5f5a5b8c9d0e1f2a3b4c5d";
    private static final String OTHER = "ffeeddccbbaa59998877665544332211";
    private static final String COMPUTER = "0000000000000000ffffffffffffffff";

    private static final Endpoint STEREO = new Endpoint("stereo", HEADSET, "BTHENUM", true, false);
    private static final Endpoint HANDS_FREE = new Endpoint("hands-free", HEADSET, "BTHHFENUM", true, false);
    private static final Endpoint MICROPHONE = new Endpoint("microphone", HEADSET, "BTHHFENUM", false, false);
    private static final Endpoint RECORDING = new Endpoint("microphone", HEADSET, "BTHHFENUM", false, true);
    private static final Endpoint OTHER_STEREO = new Endpoint("other stereo", OTHER, "BTHENUM", true, false);
    private static final Endpoint OTHER_RECORDING = new Endpoint("other microphone", OTHER, "BTHHFENUM", false, true);
    private static final Endpoint SPEAKERS = new Endpoint("speakers", COMPUTER, "HDAUDIO", true, false);
    private static final Endpoint CABLE = new Endpoint("cable", COMPUTER, "ROOT", true, false);
    private static final Endpoint DISPLAY = new Endpoint("display", "1".repeat(32), "HDAUDIO", true, false);

    @Test
    @DisplayName("only the endpoints of a Bluetooth device belong to a headset")
    void container() {
        var all = List.of(SPEAKERS, CABLE, DISPLAY, STEREO, HANDS_FREE, MICROPHONE, new Endpoint("bare", null, null, true, false));
        assertEquals(HEADSET, WasapiHeadset.containerOf(all, "stereo"));
        assertEquals(HEADSET, WasapiHeadset.containerOf(all, "hands-free"));
        for (var id : List.of("speakers", "cable", "display", "bare", "unplugged")) {
            assertNull(WasapiHeadset.containerOf(all, id), id);
        }
        assertNull(WasapiHeadset.containerOf(List.of(SPEAKERS, new Endpoint("dongle", COMPUTER, "BTHENUM", true, false)), "speakers"),
                "the container of the computer is no headset's");
        var offloaded = new Endpoint("offloaded", HEADSET, "INTELAUDIO", true, false);
        assertEquals(HEADSET, WasapiHeadset.containerOf(List.of(offloaded, MICROPHONE), "offloaded"), "played by the sound card's driver");
    }

    @Test
    @DisplayName("a headset with an endpoint per profile is heard on the hands-free one while its microphone records, and back")
    void separateEndpoints() {
        var idle = List.of(SPEAKERS, OTHER_STEREO, OTHER_RECORDING, STEREO, HANDS_FREE, MICROPHONE);
        assertTrue(WasapiHeadset.separate(idle, HEADSET));
        assertEquals(Optional.of("stereo"), WasapiHeadset.choose(idle, HEADSET, "stereo"), "only another headset records");
        var call = List.of(SPEAKERS, OTHER_STEREO, STEREO, HANDS_FREE, RECORDING);
        assertEquals(Optional.of("hands-free"), WasapiHeadset.choose(call, HEADSET, "stereo"));
        assertEquals(Optional.of("hands-free"), WasapiHeadset.choose(idle, HEADSET, "hands-free"), "the endpoint the caller chose");
    }

    @Test
    @DisplayName("a headset with one endpoint keeps it, and one without any has none, whatever else could play")
    void unifiedEndpoint() {
        var call = List.of(SPEAKERS, STEREO, RECORDING);
        assertFalse(WasapiHeadset.separate(call, HEADSET));
        assertEquals(Optional.of("stereo"), WasapiHeadset.choose(call, HEADSET, "stereo"));
        assertEquals(Optional.of("hands-free"), WasapiHeadset.choose(List.of(SPEAKERS, HANDS_FREE), HEADSET, "stereo"));
        assertEquals(Optional.empty(), WasapiHeadset.choose(List.of(SPEAKERS, CABLE, OTHER_STEREO, RECORDING), HEADSET, "stereo"));
    }
}

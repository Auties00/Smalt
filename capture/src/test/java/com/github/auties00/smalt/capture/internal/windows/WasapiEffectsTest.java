package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the reading of the effects of a capture with voice processing: an echo canceller that is on among the
 * {@code AUDIO_EFFECT}s of the stream, the WinRT identifier of an endpoint, and, on the machine's default input, the
 * state a voice session reports and the WinRT list of the endpoint's {@code Communications} effects, which stands in
 * for the stream's list before Windows 11.
 */
@EnabledOnOs(value = OS.WINDOWS, disabledReason = "[platform:windows] WASAPI runs only on Windows")
@DisplayName("effects of a voice capture on Windows")
class WasapiEffectsTest {
    private static final MemorySegment NOISE_SUPPRESSION = Com.guid("6F64ADBF-8211-11E2-8C70-2C27D7F001FA");

    private record Effect(MemorySegment id, int state) {
    }

    private static MemorySegment effects(Arena arena, List<Effect> effects) {
        var array = arena.allocate(WasapiEffects.EFFECT_SIZE * Math.max(1, effects.size()), 4);
        for (var index = 0; index < effects.size(); index++) {
            var entry = array.asSlice(WasapiEffects.EFFECT_SIZE * index, WasapiEffects.EFFECT_SIZE);
            MemorySegment.copy(effects.get(index).id(), 0, entry, 0, 16);
            entry.set(JAVA_INT, 16, 1);
            entry.set(JAVA_INT, WasapiEffects.EFFECT_STATE, effects.get(index).state());
        }
        return array;
    }

    @Test
    @DisplayName("the stream's effects name an echo canceller that is on, one that is off, or none")
    void echoCanceller() {
        try (var arena = Arena.ofConfined()) {
            var on = new Effect(WasapiEffects.ECHO_CANCELLATION, WasapiEffects.STATE_ON);
            var off = new Effect(WasapiEffects.ECHO_CANCELLATION, 0);
            var noise = new Effect(NOISE_SUPPRESSION, WasapiEffects.STATE_ON);
            assertEquals(WasapiEffects.ON, WasapiEffects.echoCanceller(effects(arena, List.of(noise, on)), 2));
            assertEquals(WasapiEffects.LISTED_OFF, WasapiEffects.echoCanceller(effects(arena, List.of(noise, off)), 2));
            assertEquals(WasapiEffects.ON, WasapiEffects.echoCanceller(effects(arena, List.of(off, on)), 2), "one is on");
            assertEquals(WasapiEffects.NOT_LISTED, WasapiEffects.echoCanceller(effects(arena, List.of(noise)), 1));
            assertEquals(WasapiEffects.NOT_LISTED, WasapiEffects.echoCanceller(effects(arena, List.of(on)), 0), "an empty list");
            assertEquals(WasapiEffects.NOT_LISTED, WasapiEffects.echoCanceller(MemorySegment.NULL, 0), "no list");
        }
    }

    @Test
    @DisplayName("the stream's list decides when it names an echo canceller, the endpoint's list otherwise")
    void combine() {
        var applied = VoiceProcessingState.APPLIED;
        var notApplied = VoiceProcessingState.NOT_APPLIED;
        var unknown = VoiceProcessingState.UNKNOWN;
        assertEquals(applied, WasapiEffects.combine(WasapiEffects.ON, null));
        assertEquals(applied, WasapiEffects.combine(WasapiEffects.ON, notApplied));
        assertEquals(notApplied, WasapiEffects.combine(WasapiEffects.LISTED_OFF, applied), "an echo canceller turned off");
        assertEquals(applied, WasapiEffects.combine(WasapiEffects.NOT_LISTED, applied), "one only the endpoint lists");
        assertEquals(notApplied, WasapiEffects.combine(WasapiEffects.NOT_LISTED, notApplied));
        assertEquals(notApplied, WasapiEffects.combine(WasapiEffects.NOT_LISTED, unknown), "an endpoint list that cannot be read");
        assertEquals(notApplied, WasapiEffects.combine(WasapiEffects.NOT_LISTED, null));
        assertEquals(applied, WasapiEffects.combine(WasapiEffects.UNREAD, applied), "Windows 10");
        assertEquals(notApplied, WasapiEffects.combine(WasapiEffects.UNREAD, notApplied), "Windows 10");
        assertEquals(unknown, WasapiEffects.combine(WasapiEffects.UNREAD, unknown), "neither list");
        assertEquals(unknown, WasapiEffects.combine(WasapiEffects.UNREAD, null), "neither list");
    }

    @Test
    @DisplayName("an endpoint's WinRT identifier is its device interface path")
    void deviceId() {
        assertEquals("\\\\?\\SWD#MMDEVAPI#{0.0.1.00000000}.{8d6a1e9c-2b14-4b6c-9a51-0c7d3f4e2a10}#{2eef81be-33fa-4800-9670-1cd474972c3f}",
                WasapiEffects.deviceId("{0.0.1.00000000}.{8d6a1e9c-2b14-4b6c-9a51-0c7d3f4e2a10}"));
    }

    @Test
    @DisplayName("a voice capture of the default input reports what the system lists, and the endpoint has a WinRT list")
    void defaultInput() throws CaptureException, InterruptedException {
        var input = AudioDevices.defaultInput();
        Skip.unlessDevice(input.isPresent(), "audio-input", "no input");
        var voice = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).build();
        VoiceProcessingState stream;
        try (var session = AudioDevices.openCapture(input.get(), voice)) {
            session.read();
            stream = session.voiceProcessing();
        }
        try (var session = AudioDevices.openCapture(input.get(), AudioStreamOptions.forVoice())) {
            assertEquals(VoiceProcessingState.OFF, session.voiceProcessing());
        }
        var endpoint = Apartment.call("smalt-test-effects", () -> {
            try (var arena = Arena.ofConfined(); var effects = WasapiEffects.ofEndpoint(input.get().id(), arena)) {
                return effects.source() + " " + effects.state();
            }
        });
        System.out.println("voice processing of " + input.get().name() + ": the stream " + stream + ", the endpoint's "
                           + "Communications effects " + endpoint);
        assertNotEquals(VoiceProcessingState.OFF, stream);
        assertNotEquals(VoiceProcessingState.UNKNOWN, stream, "Windows 10 and later list the effects");
        // Windows.Media.Effects is optional on Windows Server: a system without it reads only the stream's list
        assertTrue(endpoint.equals("none UNKNOWN") || endpoint.startsWith("AudioCaptureEffectsManager ") && !endpoint.endsWith(" UNKNOWN"),
                endpoint);
    }
}

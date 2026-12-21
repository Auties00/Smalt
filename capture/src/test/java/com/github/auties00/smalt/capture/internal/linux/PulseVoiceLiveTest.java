package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opens a capture with voice processing of the default input. On PipeWire's {@code pipewire-pulse} the session must
 * record the source of its own echo canceller, which goes away with the session; PulseAudio has its filter and no such
 * source appears. CI runs it against PulseAudio and, with {@code PULSE_SERVER}, against {@code pipewire-pulse}.
 */
@DisplayName("voice processing on the sound server (live)")
@EnabledOnOs(value = OS.LINUX, disabledReason = "[platform:linux] the Linux backend runs only on Linux")
class PulseVoiceLiveTest {
    private static final Pattern SOURCE = Pattern.compile("(?m)^\\s*Source: (\\d+)$");

    private static PulseServer.Device canceller(PulseServer.Snapshot snapshot) {
        var found = snapshot.sources().stream().filter(source -> source.name().startsWith(PipeWireEchoCancel.PREFIX)).toList();
        assertTrue(found.size() <= 1, found.toString());
        return found.isEmpty() ? null : found.getFirst();
    }

    @Test
    @DisplayName("a capture with voice processing on PipeWire records its echo canceller's source, which goes with it")
    void echoCanceller() {
        var before = PulseLiveTest.snapshot();
        var pipewire = before.server().contains("PipeWire");
        assertEquals(null, canceller(before), "an echo canceller of this process outlived its session");
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var input = AudioDevices.defaultInput().orElseThrow();
            var options = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).build();
            try (var session = AudioDevices.openCapture(input, options)) {
                var samples = new float[session.sampleRate() / 10 * session.channels()];
                for (var index = 0; index < 5; index++) {
                    assertEquals(session.sampleRate() / 10, session.read(samples, 0, session.sampleRate() / 10));
                }
                var canceller = canceller(PulseLiveTest.snapshot());
                if (!pipewire) {
                    assertEquals(null, canceller, "PulseAudio inserts its own filter");
                    return;
                }
                assertTrue(canceller != null, "no echo canceller on " + before.server());
                var recorded = false;
                var outputs = PulseLiveTest.pactl("list", "source-outputs");
                for (var block : outputs.split("(?m)^(?=Source Output #)")) {
                    var source = SOURCE.matcher(block);
                    if (block.contains("application.process.id = \"" + ProcessHandle.current().pid() + "\"")
                            && !block.contains("node.name = \"" + PipeWireEchoCancel.PREFIX) && source.find()) {
                        assertEquals(String.valueOf(canceller.index()), source.group(1), block);
                        recorded = true;
                    }
                }
                assertTrue(recorded, "the session's stream is not listed: " + outputs);
            }
            var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (canceller(PulseLiveTest.snapshot()) != null) {
                assertTrue(System.nanoTime() < deadline, "the echo canceller outlives the session");
                Thread.sleep(50);
            }
        });
    }
}

package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.time.Duration;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Opens captures with voice processing. Of the default input: on PipeWire's {@code pipewire-pulse} the session must
 * record the source of its own echo canceller, which goes away with the session, and report it applied; PulseAudio has
 * its filter and no such source appears. Of an echo canceller the user loaded ({@code module-echo-cancel}, which
 * {@code pipewire-pulse} runs as PipeWire's): the session reports it applied, and a stream moved off it and back
 * reports each change. The state a session reports is checked against the name of the source {@code pactl} lists for
 * its stream. CI runs it against PulseAudio and, with {@code PULSE_SERVER}, against {@code pipewire-pulse}.
 */
@DisplayName("voice processing on the sound server (live)")
@EnabledOnOs(value = OS.LINUX, disabledReason = "[platform:linux] the Linux backend runs only on Linux")
class PulseVoiceLiveTest {
    private static final Pattern SOURCE = Pattern.compile("(?m)^\\s*Source: (\\d+)$");

    private static final Pattern OUTPUT = Pattern.compile("^Source Output #(\\d+)");

    private static final Pattern PERCENT = Pattern.compile("\\d+%");

    private static final Pattern NAME = Pattern.compile("(?m)^\\s*Name: (\\S+)$");

    /**
     * The echo canceller the user loads, the null sink it takes the echo from (PulseAudio refuses a sink with its own
     * monitor), and the monitor CI makes the default source, which it processes.
     */
    private static final String CANCELLER = "smalt_ec";

    private static final String REFERENCE = "smalt_ec_reference";

    private static final String MONITOR = "smalt.monitor";

    private static final Duration SETTLE = Duration.ofSeconds(10);

    /**
     * The stream of this process's session, and the index of the source it records.
     */
    private record Output(int index, int source) {
    }

    private static Output output() throws IOException, InterruptedException {
        var outputs = PulseLiveTest.pactl("list", "source-outputs");
        Output found = null;
        for (var block : outputs.split("(?m)^(?=Source Output #)")) {
            var header = OUTPUT.matcher(block);
            var source = SOURCE.matcher(block);
            if (header.find() && block.contains("application.process.id = \"" + ProcessHandle.current().pid() + "\"")
                    && !block.contains("node.name = \"" + PipeWireEchoCancel.PREFIX) && source.find()) {
                assertNull(found, "one stream of this process: " + outputs);
                found = new Output(Integer.parseInt(header.group(1)), Integer.parseInt(source.group(1)));
            }
        }
        assertNotNull(found, "the session's stream is not listed: " + outputs);
        return found;
    }

    private static String sourceName(int index) throws IOException, InterruptedException {
        var sources = PulseLiveTest.pactl("list", "sources");
        for (var block : sources.split("(?m)^(?=Source #)")) {
            var name = NAME.matcher(block);
            if (block.startsWith("Source #" + index + "\n") && name.find()) {
                return name.group(1);
            }
        }
        return fail("source " + index + " is not listed: " + sources);
    }

    /**
     * Returns the state a stream on a source of this test's fixtures calls for: applied on an echo canceller (the one
     * the user loaded, the session's own, or the one PulseAudio's {@code module-filter-apply} names after the source it
     * processes, of the monitor or of the user's canceller), not applied on the monitor of the null sink.
     */
    private static VoiceProcessingState expected(String source) {
        if (source.equals(CANCELLER) || source.equals(CANCELLER + ".echo-cancel")
            || source.startsWith(PipeWireEchoCancel.PREFIX) && !source.endsWith(".monitor")
            || source.equals(MONITOR + ".echo-cancel")) {
            return VoiceProcessingState.APPLIED;
        }
        assertEquals(MONITOR, source, "a source of the fixtures");
        return VoiceProcessingState.NOT_APPLIED;
    }

    /**
     * Waits until the session reports the state the source of its stream calls for, the same source before and after
     * the state is read, and returns that source's name.
     */
    private static String settled(AudioCaptureSession session) throws IOException, InterruptedException {
        var deadline = System.nanoTime() + SETTLE.toNanos();
        while (true) {
            var before = sourceName(output().source());
            var state = session.voiceProcessing();
            var after = sourceName(output().source());
            if (before.equals(after) && state == expected(after)) {
                return after;
            }
            assertTrue(System.nanoTime() < deadline, "the session reports " + state + " on " + after);
            Thread.sleep(50);
        }
    }

    private static void awaitSource(String name, boolean listed) throws InterruptedException {
        var deadline = System.nanoTime() + SETTLE.toNanos();
        while (PulseDevices.lists(PulseLiveTest.snapshot(), false, name) != listed) {
            assertTrue(System.nanoTime() < deadline, name + (listed ? " does not appear" : " does not go"));
            Thread.sleep(50);
        }
    }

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
                var recording = settled(session);
                System.out.println("a voice capture of the default input on " + before.server() + " records " + recording + ": "
                                   + session.voiceProcessing());
                if (!pipewire) {
                    assertEquals(null, canceller, "PulseAudio inserts its own filter");
                    return;
                }
                assertEquals(VoiceProcessingState.APPLIED, session.voiceProcessing());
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

    @Test
    @DisplayName("a capture with voice processing of an echo canceller the user loaded reports it, and follows a move off it and back")
    void userCanceller() {
        var before = PulseLiveTest.snapshot();
        var pipewire = before.server().contains("PipeWire");
        assertTimeoutPreemptively(Duration.ofSeconds(90), () -> {
            var volume = PulseLiveTest.pactl("get-source-volume", MONITOR);
            var reference = PulseLiveTest.pactl("load-module", "module-null-sink", "sink_name=" + REFERENCE).trim();
            String module = null;
            try {
                module = PulseLiveTest.pactl("load-module", "module-echo-cancel", "source_name=" + CANCELLER,
                        "sink_name=" + CANCELLER + "_sink", "source_master=" + MONITOR, "sink_master=" + REFERENCE).trim();
                awaitSource(CANCELLER, true);
                var options = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).build();
                var named = AudioDevices.input(PulseDevices.PREFIX + CANCELLER).orElseThrow();
                try (var session = AudioDevices.openCapture(named, options)) {
                    // PulseAudio's module-filter-apply may put a filter of its own on the canceller
                    var source = settled(session);
                    assertTrue(source.equals(CANCELLER) || source.equals(CANCELLER + ".echo-cancel"), source);
                    assertEquals(VoiceProcessingState.APPLIED, session.voiceProcessing());
                    assertNull(canceller(PulseLiveTest.snapshot()), "an echo canceller on top of the user's");
                }
                PulseLiveTest.pactl("set-default-source", CANCELLER);
                // the ALSA default device follows the server's default source, and its stream may move; the default
                // input AudioDevices lists is the named source, whose session ends when it is moved
                var following = AudioDevices.input(AlsaDevices.DEFAULT).orElseThrow();
                try (var session = AudioDevices.openCapture(following, options)) {
                    var source = settled(session);
                    assertTrue(source.equals(CANCELLER) || source.equals(CANCELLER + ".echo-cancel"), source);
                    PulseLiveTest.pactl("move-source-output", String.valueOf(output().index()), MONITOR);
                    var moved = settled(session);
                    System.out.println("a voice capture moved to " + MONITOR + " on " + before.server() + " records " + moved
                                       + ": " + session.voiceProcessing());
                    if (pipewire) {
                        assertEquals(MONITOR, moved);
                        assertEquals(VoiceProcessingState.NOT_APPLIED, session.voiceProcessing());
                    }
                    PulseLiveTest.pactl("move-source-output", String.valueOf(output().index()), CANCELLER);
                    source = settled(session);
                    assertTrue(source.equals(CANCELLER) || source.equals(CANCELLER + ".echo-cancel"), source);
                    assertEquals(VoiceProcessingState.APPLIED, session.voiceProcessing());
                    var samples = new float[session.sampleRate() / 10 * session.channels()];
                    assertEquals(session.sampleRate() / 10, session.read(samples, 0, session.sampleRate() / 10),
                            "the session goes on across the moves");
                }
            } finally {
                if (before.defaultSource() != null) {
                    PulseLiveTest.pactl("set-default-source", before.defaultSource());
                }
                if (module != null) {
                    PulseLiveTest.pactl("unload-module", module);
                    awaitSource(CANCELLER, false);
                }
                PulseLiveTest.pactl("unload-module", reference);
                // the gain control of PulseAudio's module sets its source to a third of its volume and leaves it there,
                // which the loopback tests, whose turn may come after this one, would take for a quiet capture
                var level = PERCENT.matcher(volume);
                assertTrue(level.find(), volume);
                PulseLiveTest.pactl("set-source-volume", MONITOR, level.group());
            }
        });
    }
}

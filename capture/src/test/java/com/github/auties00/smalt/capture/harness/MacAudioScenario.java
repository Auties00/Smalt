package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.sim.SimMac;
import com.github.auties00.smalt.capture.harness.sim.VirtualTime;
import com.github.auties00.smalt.capture.internal.audio.AudioBackend;
import com.github.auties00.smalt.capture.internal.macos.CoreAudioBackend;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** What the macOS sessions do while the simulated Mac of {@link SimMac} changes under them. */
public final class MacAudioScenario implements Supplier<Map<String, Object>> {
    /** A process id no process of the machine has. */
    private static final long PLAYER = 40_000_000L;

    private static final AudioStreamOptions STEREO = AudioStreamOptions.builder().sampleRate(48_000).channels(2)
            .bufferDuration(Duration.ofSeconds(1)).build();

    private final String name;

    private final int[] numbers;

    private final Map<String, Object> result = new LinkedHashMap<>();

    private final AudioBackend backend = new CoreAudioBackend();

    private final SimMac.Device speakers = SimMac.addDevice("speakers", 0, 2);

    private final SimMac.Device headphones = SimMac.addDevice("headphones", 0, 2);

    private final SimMac.Device microphone = SimMac.addDevice("microphone", 2, 0);

    private final SimMac.App player = SimMac.addApp(PLAYER, 0.4);

    public MacAudioScenario(String name, int[] numbers) {
        this.name = name;
        this.numbers = numbers;
    }

    @Override
    public Map<String, Object> get() {
        try {
            switch (name) {
                case "gate" -> gate();
                case "include-switch" -> followed(ProcessLoopbackMode.INCLUDE_TREE, () -> SimMac.defaultOutput(headphones));
                case "exclude-switch" -> followed(ProcessLoopbackMode.EXCLUDE_TREE, () -> SimMac.defaultOutput(headphones));
                case "include-elsewhere" -> {
                    player.device = headphones;
                    followed(ProcessLoopbackMode.INCLUDE_TREE, () -> {
                    });
                }
                case "include-late" -> late();
                case "include-exit" -> followed(ProcessLoopbackMode.INCLUDE_TREE, this::exit);
                case "include-removed" -> followed(ProcessLoopbackMode.INCLUDE_TREE, () -> SimMac.remove(speakers));
                case "include-rate" -> followed(ProcessLoopbackMode.INCLUDE_TREE, () -> SimMac.rate(speakers, 44_100));
                case "loopback" -> loopback(() -> {
                });
                case "loopback-switch" -> {
                    // the player stays where it is: a loopback is of a device
                    player.device = speakers;
                    loopback(() -> SimMac.defaultOutput(headphones));
                }
                case "loopback-removed" -> loopback(() -> SimMac.remove(speakers));
                case "loopback-rate" -> loopback(() -> SimMac.rate(speakers, 44_100));
                case "loopback-stalled" -> loopback(() -> SimMac.tapsStalled = true);
                case "loopback-stalled-once" -> loopback(() -> {
                    SimMac.tapsStalled = true;
                    VirtualTime.at(VirtualTime.nanoTime() + 1_000_000_000L, () -> SimMac.tapsStalled = false);
                });
                case "loopback-idle" -> loopback(() -> {
                    player.playing = false;
                    VirtualTime.at(VirtualTime.nanoTime() + 60_000_000_000L, () -> player.playing = true);
                    VirtualTime.advance(Duration.ofSeconds(60));
                });
                case "loopback-refused" -> refused();
                case "capture" -> capture(() -> {
                });
                case "capture-paused" -> capture(() -> {
                    recorder.pause(3_000);
                    VirtualTime.advance(Duration.ofSeconds(4));
                });
                case "capture-switch" -> capture(() -> SimMac.defaultInput(SimMac.addDevice("headset", 1, 0)));
                case "capture-removed" -> capture(() -> SimMac.remove(microphone));
                case "capture-rate" -> capture(() -> SimMac.rate(microphone, 44_100));
                case "voice-switch" -> voiceSwitch();
                case "voice-state" -> voiceState();
                case "playback" -> playback(0);
                case "playback-late" -> playback(1);
                case "playback-removed" -> playbackRemoved();
                case "own-broken" -> ownBroken();
                case "devices" -> devices();
                default -> throw new IllegalArgumentException(name);
            }
        } catch (CaptureException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
        return result;
    }

    /** Records an application whose sound is gated by exact zeros: on and off, in tenths of a millisecond. */
    private void gate() throws CaptureException, InterruptedException {
        var on = numbers[0] * 48L / 10;
        var period = on + numbers[1] * 48L / 10;
        var options = STEREO.toBuilder().period(Duration.ofNanos((numbers[2] * 1_000_000_000L + 47_999) / 48_000)).build();
        // a stretch without a gap every eight seconds lets a loopback that gave up start over
        player.gate = frame -> (frame + numbers[3]) % period < on || frame / 48_000 % 8 == 0;
        player.playing = true;
        try (var session = backend.openLoopback(backend.defaultOutput().orElseThrow(), options)) {
            var recorder = new SimRecorder(session, this::tapped, null);
            VirtualTime.advance(Duration.ofSeconds(60));
            recorder.report(result);
            result.put("rebuilds", SimMac.tapsCreated - 1);
        }
    }

    private float tapped(long frame, int channel) {
        var sample = player.sample(frame);
        return channel == 0 ? sample : -sample / 2;
    }

    private static float recorded(SimMac.Device device, long frame, int channel) {
        var sample = device.input(frame);
        return channel == 0 ? sample : -sample / 2;
    }

    private void exit() {
        player.playing = false;
        SimMac.exit(player);
    }

    private void followed(ProcessLoopbackMode mode, Runnable change) throws CaptureException, InterruptedException {
        player.playing = true;
        // what is left out is a process that plays nothing
        var process = mode == ProcessLoopbackMode.INCLUDE_TREE ? PLAYER : PLAYER + 1;
        try (var session = backend.openProcessLoopback(process, mode, STEREO)) {
            changed(new SimRecorder(session, this::tapped,
                    frame -> SimMac.recordedAt(player.device == null ? speakers : player.device, frame)), change);
        }
    }

    private void late() throws CaptureException, InterruptedException {
        try (var session = backend.openProcessLoopback(PLAYER + 2, ProcessLoopbackMode.INCLUDE_TREE, STEREO)) {
            changed(new SimRecorder(session, (frame, channel) -> channel == 0 ? started.sample(frame)
                    : -started.sample(frame) / 2, null), () -> {
                started = SimMac.addApp(PLAYER + 2, 0.3);
                started.playing = true;
            });
        }
    }

    private SimMac.App started;

    private SimRecorder recorder;

    private void loopback(Runnable change) throws CaptureException, InterruptedException {
        player.playing = true;
        try (var session = backend.openLoopback(backend.defaultOutput().orElseThrow(), STEREO)) {
            changed(new SimRecorder(session, this::tapped, frame -> SimMac.recordedAt(speakers, frame)), change);
        }
    }

    private void capture(Runnable change) throws CaptureException, InterruptedException {
        try (var session = backend.openCapture(backend.defaultInput().orElseThrow(), STEREO)) {
            changed(new SimRecorder(session, (frame, channel) -> recorded(microphone, frame, channel),
                    frame -> SimMac.recordedAt(microphone, frame)), change);
        }
    }

    /** Records two seconds, makes a change and records on for thirty. */
    private void changed(SimRecorder recorder, Runnable change) {
        this.recorder = recorder;
        VirtualTime.advance(Duration.ofSeconds(2));
        result.put("before", recorder.heard());
        var taps = SimMac.tapsCreated;
        change.run();
        var from = VirtualTime.nanoTime();
        // the callbacks under way still have what came before the change
        VirtualTime.advance(Duration.ofMillis(50));
        var had = recorder.heard();
        var back = VirtualTime.advanceUntil(Duration.ofSeconds(30), () -> recorder.heard() > had + 480);
        result.put("backMillis", back ? (VirtualTime.nanoTime() - from) / 1_000_000 : -1L);
        VirtualTime.advance(Duration.ofSeconds(30));
        recorder.report(result);
        if (name.endsWith("-rate")) {
            // what came at the end, and what the device played or recorded at its new rate
            result.put("tail", recorder.tail());
            var device = name.startsWith("capture") ? microphone : speakers;
            var first = SimMac.frame(device) - 3L * device.rate;
            var played = new float[2][3 * device.rate];
            for (var frame = 0; frame < played[0].length; frame++) {
                for (var channel = 0; channel < 2; channel++) {
                    played[channel][frame] = name.startsWith("capture") ? recorded(device, first + frame, channel)
                            : tapped(first + frame, channel);
                }
            }
            result.put("played", played);
        }
        result.put("failedMillis", recorder.failedMillis(from));
        result.put("rebuilds", SimMac.tapsCreated - taps);
    }

    private void refused() throws CaptureException, InterruptedException {
        SimMac.permission = 2;
        player.playing = true;
        try (var session = backend.openLoopback(backend.defaultOutput().orElseThrow(), STEREO)) {
            var recorder = new SimRecorder(session, this::tapped, null);
            VirtualTime.advance(Duration.ofSeconds(60));
            result.put("waited", !recorder.over());
            SimMac.permission = 1;
            VirtualTime.advance(Duration.ofSeconds(30));
            recorder.report(result);
        }
    }

    private void voiceSwitch() throws CaptureException, InterruptedException {
        var options = AudioStreamOptions.builder().voiceProcessing(true).build();
        try (var session = backend.openCapture(backend.defaultInput().orElseThrow(), options)) {
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("before", session.voiceProcessing().name());
            SimMac.defaultOutput(headphones);
            var from = VirtualTime.nanoTime();
            var back = VirtualTime.advanceUntil(Duration.ofSeconds(30), () -> SimMac.units().stream()
                    .anyMatch(unit -> unit.output() == headphones.object)
                    && session.voiceProcessing() == VoiceProcessingState.APPLIED);
            result.put("backMillis", back ? (VirtualTime.nanoTime() - from) / 1_000_000 : -1L);
            result.put("after", session.voiceProcessing().name());
        }
    }

    /** What the state says of a unit that bypasses its processing and of one that does not answer. */
    private void voiceState() throws CaptureException, InterruptedException {
        var options = AudioStreamOptions.builder().voiceProcessing(true).build();
        for (var bypass : new int[]{0, 1, -1}) {
            SimMac.bypass = bypass;
            try (var session = backend.openCapture(backend.defaultInput().orElseThrow(), options)) {
                VirtualTime.advance(Duration.ofSeconds(1));
                result.put("bypass " + bypass, session.voiceProcessing().name());
            }
        }
        try (var session = backend.openCapture(backend.defaultInput().orElseThrow(), STEREO)) {
            result.put("off", session.voiceProcessing().name());
        }
    }

    /** Plays a counter for ten seconds, with late cycles in the middle when asked. */
    private void playback(int late) throws CaptureException, InterruptedException {
        try (var session = backend.openPlayback(backend.defaultOutput().orElseThrow(), STEREO)) {
            var frames = 480_000;
            var written = Thread.ofPlatform().daemon().start(() -> {
                try {
                    session.write(counter(frames), 0, frames);
                } catch (CaptureException | InterruptedException failure) {
                    result.put("failure", failure.toString());
                }
            });
            VirtualTime.advance(Duration.ofSeconds(5));
            var unit = SimMac.units().getFirst();
            var starts = unit.starts();
            if (late > 0) {
                // a late cycle every tenth of a second, for two seconds
                for (var cycle = 0; cycle < 20; cycle++) {
                    unit.lateCycle(512, 0);
                    VirtualTime.advance(Duration.ofMillis(100));
                }
            }
            result.put("restarts", unit.starts() - starts);
            written.join();
            VirtualTime.advance(Duration.ofSeconds(2));
            var played = unit.played();
            var expected = 1;
            var wrong = 0;
            for (var sample : played) {
                if (sample == expected / 1_048_576f) {
                    expected++;
                } else if (sample != 0) {
                    wrong++;
                }
            }
            result.put("played", expected - 1);
            result.put("wrong", wrong);
            result.put("underruns", session.underruns());
        }
    }

    private static float[] counter(int frames) {
        var samples = new float[2 * frames];
        for (var frame = 0; frame < frames; frame++) {
            samples[2 * frame] = (frame + 1) / 1_048_576f;
            samples[2 * frame + 1] = samples[2 * frame];
        }
        return samples;
    }

    private void playbackRemoved() throws CaptureException, InterruptedException {
        try (var session = backend.openPlayback(backend.defaultOutput().orElseThrow(), STEREO)) {
            WriteFailures.report(session, () -> SimMac.remove(speakers), result);
        }
    }

    /** Records this process's own playback after a late cycle, when macOS cuts each block of it short. */
    private void ownBroken() throws CaptureException, InterruptedException {
        var output = backend.defaultOutput().orElseThrow();
        try (var playback = backend.openPlayback(output, STEREO); var session = backend.openLoopback(output, STEREO)) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    playback.write(counter(960_000), 0, 960_000);
                } catch (CaptureException | InterruptedException failure) {
                    result.put("failure", failure.toString());
                }
            });
            var sound = (SimRecorder.Sound) (frame, channel) -> channel == 0 ? (frame + 1) / 1_048_576f
                    : -(frame + 1) / 1_048_576f / 2;
            var recorder = new SimRecorder(session, sound, null);
            VirtualTime.advance(Duration.ofSeconds(3));
            result.put("before", recorder.right());
            // cut short without a jump of the time, so that only the loopback can notice
            SimMac.units().getFirst().lateCycle(0, 120);
            VirtualTime.advance(Duration.ofSeconds(2));
            var had = recorder.right();
            VirtualTime.advance(Duration.ofSeconds(5));
            result.put("rightInFiveSeconds", recorder.right() - had);
            recorder.report(result);
        }
    }

    private void devices() throws CaptureException {
        var events = new ArrayList<String>();
        try (var _ = backend.watch(event -> events.add(event.toString()))) {
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("outputs", backend.outputs().stream().map(device -> device.id() + device.defaultDevice()).toList());
            result.put("inputs", backend.inputs().stream().map(device -> device.id() + device.defaultDevice()).toList());
            var added = SimMac.addDevice("dock", 0, 8);
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("added", List.copyOf(events));
            events.clear();
            SimMac.defaultOutput(added);
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("default", List.copyOf(events));
            result.put("listed", backend.outputs().stream().map(device -> device.id() + device.defaultDevice()
                    + device.formats().getFirst().channels()).toList());
            events.clear();
            SimMac.remove(added);
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("removed", List.copyOf(events));
        }
    }
}

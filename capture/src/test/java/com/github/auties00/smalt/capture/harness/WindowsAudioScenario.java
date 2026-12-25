package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.sim.SimWindows;
import com.github.auties00.smalt.capture.harness.sim.VirtualTime;
import com.github.auties00.smalt.capture.internal.audio.AudioBackend;
import com.github.auties00.smalt.capture.internal.windows.WasapiAudioBackend;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** What the Windows sessions do while the simulated audio service of {@link SimWindows} changes under them. */
public final class WindowsAudioScenario implements Supplier<Map<String, Object>> {
    private static final AudioStreamOptions STEREO = AudioStreamOptions.builder().sampleRate(48_000).channels(2)
            .bufferDuration(Duration.ofSeconds(1)).build();

    private final String name;

    private final int code;

    private final Map<String, Object> result = new LinkedHashMap<>();

    private final AudioBackend backend = new WasapiAudioBackend();

    private final SimWindows.Endpoint speakers = SimWindows.add("speakers", true);

    private final SimWindows.Endpoint headphones = SimWindows.add("headphones", true);

    private final SimWindows.Endpoint microphone = SimWindows.add("microphone", false);

    private SimRecorder recorder;

    private final SimWindows.Endpoint line = SimWindows.add("line", false);

    /**
     * Creates a scenario.
     *
     * @param name its name: the session and the change
     * @param code the code the calls give after a failure
     */
    public WindowsAudioScenario(String name, int code) {
        this.name = name;
        this.code = code;
    }

    @Override
    public Map<String, Object> get() {
        try {
            switch (name) {
                case "capture" -> record(false, () -> {
                });
                case "capture-silenced" -> record(false, () -> microphone.silence(4_800));
                case "capture-removed" -> record(false, () -> SimWindows.remove(microphone));
                case "capture-failed" -> record(false, () -> SimWindows.fail(microphone, code));
                case "capture-switch" -> record(false, () -> SimWindows.makeDefault(line));
                case "capture-paused" -> record(false, () -> recorder.pause(3_000));
                case "capture-lost" -> record(false, () -> microphone.lose(4_800));
                case "loopback" -> record(true, () -> {
                });
                case "loopback-silenced" -> record(true, () -> speakers.silence(4_800));
                case "loopback-removed" -> record(true, () -> SimWindows.remove(speakers));
                case "loopback-failed" -> record(true, () -> SimWindows.fail(speakers, code));
                case "loopback-switch" -> record(true, () -> SimWindows.makeDefault(headphones));
                case "loopback-lost" -> record(true, () -> speakers.lose(4_800));
                case "playback" -> playback();
                case "playback-removed" -> playbackFailed(() -> SimWindows.remove(speakers));
                case "playback-failed" -> playbackFailed(() -> SimWindows.fail(speakers, code));
                case "volume" -> volume();
                case "devices" -> devices();
                default -> throw new IllegalArgumentException(name);
            }
        } catch (CaptureException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
        return result;
    }

    private void record(boolean loopback, Runnable change) throws CaptureException, InterruptedException {
        try (var session = loopback ? backend.openLoopback(backend.defaultOutput().orElseThrow(), STEREO)
                : backend.openCapture(backend.defaultInput().orElseThrow(), STEREO)) {
            recorder = new SimRecorder(session, (loopback ? speakers : microphone)::sample,
                    (loopback ? speakers : microphone)::timeOf);
            VirtualTime.advance(Duration.ofSeconds(2));
            result.put("before", recorder.right());
            var from = VirtualTime.nanoTime();
            change.run();
            VirtualTime.advance(Duration.ofSeconds(30));
            recorder.report(result);
            result.put("failedMillis", recorder.failedMillis(from));
        }
    }

    private void playback() throws CaptureException, InterruptedException {
        try (var session = backend.openPlayback(backend.defaultOutput().orElseThrow(), STEREO)) {
            var frames = 96_000;
            var samples = new float[2 * frames];
            for (var frame = 0; frame < frames; frame++) {
                samples[2 * frame] = (frame + 1) / 1_048_576f;
                samples[2 * frame + 1] = -samples[2 * frame];
            }
            var writer = Thread.ofPlatform().daemon().start(() -> {
                try {
                    session.write(samples, 0, frames);
                } catch (CaptureException | InterruptedException failure) {
                    result.put("failure", failure.toString());
                }
            });
            writer.join();
            VirtualTime.advance(Duration.ofSeconds(2));
            var expected = 1;
            var wrong = 0;
            for (var frame : speakers.played()) {
                if (frame[0] == expected / 1_048_576f && frame[1] == -frame[0]) {
                    expected++;
                } else if (frame[0] != 0 || frame[1] != 0) {
                    wrong++;
                }
            }
            result.put("played", expected - 1);
            result.put("wrong", wrong);
        }
    }

    private void playbackFailed(Runnable change) throws CaptureException, InterruptedException {
        try (var session = backend.openPlayback(backend.defaultOutput().orElseThrow(), STEREO)) {
            WriteFailures.report(session, change, result);
        }
    }

    /** Compares the volume and the mute with what the endpoint's own control holds. */
    private void volume() throws CaptureException {
        var output = backend.defaultOutput().orElseThrow();
        var levels = new ArrayList<List<Float>>();
        for (var level : new float[]{0, 0.1f, 0.25f, 0.5f, 0.8f, 1}) {
            backend.setVolume(output, level);
            levels.add(List.of(level, speakers.volume));
            speakers.volume = level / 2;
            levels.add(List.of(level / 2, backend.volume(output)));
        }
        result.put("levels", levels);
        backend.setMuted(output, true);
        var set = speakers.muted;
        speakers.muted = false;
        result.put("muted", List.of(set, !backend.muted(output)));
        result.put("others", List.of(headphones.volume, microphone.volume));
        // another output than the default one
        var before = speakers.volume;
        backend.setVolume(backend.output(headphones.id).orElseThrow(), 0.3f);
        levels.add(List.of(0.3f, headphones.volume));
        levels.add(List.of(before, speakers.volume));
    }

    private void devices() throws CaptureException {
        var events = new ArrayList<String>();
        try (var _ = backend.watch(event -> events.add(event.toString()))) {
            result.put("outputs", backend.outputs().stream().map(device -> device.id() + device.defaultDevice()).toList());
            result.put("inputs", backend.inputs().stream().map(device -> device.id() + device.defaultDevice()).toList());
            var dock = SimWindows.add("dock", true);
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("added", List.copyOf(events));
            events.clear();
            SimWindows.makeDefault(dock);
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("default", List.copyOf(events));
            result.put("listed", backend.outputs().stream().map(device -> device.id() + device.defaultDevice()).toList());
            events.clear();
            SimWindows.remove(dock);
            VirtualTime.advance(Duration.ofSeconds(1));
            result.put("removed", List.copyOf(events));
        }
    }
}

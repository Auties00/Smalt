package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * The state of the machine's sound devices and cameras that a session must leave as it was, read by the system's own
 * tools: volumes, mutes, defaults, formats and camera controls.
 *
 * @param values each value by its name
 * @param players the processes whose sound is audible now, where the system tells
 */
record SystemState(Map<String, String> values, List<Long> players) {
    /** Reads the state. */
    static SystemState read() throws IOException, InterruptedException {
        return switch (Platform.current()) {
            case WINDOWS -> windows();
            case MACOS -> macos();
            case LINUX -> linux();
            default -> new SystemState(Map.of(), List.of());
        };
    }

    /**
     * States the rule that the state is as it was before.
     *
     * @param run the case
     * @param before the state before the case
     */
    static void unchanged(CaseRun run, SystemState before) throws IOException, InterruptedException {
        // a server restores what a stream changed a moment after the stream ends
        var after = read();
        for (var attempt = 0; attempt < 5 && !after.values.equals(before.values); attempt++) {
            Thread.sleep(500);
            after = read();
        }
        var names = new TreeSet<>(before.values.keySet());
        names.addAll(after.values.keySet());
        var changed = new StringBuilder();
        for (var name : names) {
            var old = before.values.get(name);
            var now = after.values.get(name);
            if (old == null || !old.equals(now)) {
                changed.append(name).append(": ").append(old).append(" -> ").append(now).append("; ");
            }
        }
        run.expect("state-unchanged", changed.isEmpty(), "the session left the system changed: " + changed);
    }

    /** Runs a tool and returns what it prints. */
    static String run(String... command) throws IOException, InterruptedException {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly();
            throw new IllegalStateException(String.join(" ", command) + " failed: " + output);
        }
        return output;
    }

    /** Returns a script of the harness. */
    static Path script(String name) {
        var directory = Path.of("").toAbsolutePath();
        while (!Files.exists(directory.resolve("tools/harness/capture"))) {
            directory = directory.getParent();
        }
        return directory.resolve("tools/harness/capture").resolve(name);
    }

    @SuppressWarnings("unchecked")
    private static SystemState windows() throws IOException, InterruptedException {
        var text = run("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script("windows-audio-state.ps1").toString());
        var state = (Map<String, Object>) Json.parse(text.substring(text.indexOf('{')).strip());
        var values = new TreeMap<String, String>();
        for (var entry : (List<Object>) state.get("devices")) {
            var device = (Map<String, Object>) entry;
            for (var key : List.of("defaults", "volume", "muted", "rate", "channels", "bits")) {
                values.put(device.get("name") + " " + device.get("direction") + " " + key, String.valueOf(device.get(key)));
            }
        }
        return new SystemState(values, ((List<Object>) state.get("streams")).stream()
                .map(stream -> ((Number) ((Map<String, Object>) stream).get("pid")).longValue()).toList());
    }

    @SuppressWarnings("unchecked")
    private static SystemState macos() throws IOException, InterruptedException {
        var values = new TreeMap<String, String>();
        var profile = (Map<String, Object>) Json.parse(run("system_profiler", "SPAudioDataType", "-json"));
        for (var group : (List<Object>) profile.get("SPAudioDataType")) {
            for (var item : (List<Object>) ((Map<String, Object>) group).getOrDefault("_items", List.of())) {
                var device = (Map<String, Object>) item;
                device.forEach((key, value) -> values.put(device.get("_name") + " " + key, String.valueOf(value)));
            }
        }
        values.put("volumes of the defaults", run("osascript", "-e", "get volume settings").strip());
        return new SystemState(values, List.of());
    }

    @SuppressWarnings("unchecked")
    private static SystemState linux() throws IOException, InterruptedException {
        var values = new TreeMap<String, String>();
        values.put("default sink", run("pactl", "get-default-sink").strip());
        values.put("default source", run("pactl", "get-default-source").strip());
        for (var kind : List.of("sinks", "sources")) {
            for (var item : (List<Object>) Json.parse(run("pactl", "-f", "json", "list", kind))) {
                var device = (Map<String, Object>) item;
                for (var key : List.of("volume", "mute", "sample_specification")) {
                    values.put(kind + " " + device.get("name") + " " + key, String.valueOf(device.get(key)));
                }
            }
        }
        // the controls of the cameras of the fixtures
        for (var node : List.of("/dev/video10", "/dev/video30")) {
            if (Files.exists(Path.of(node))) {
                run("v4l2-ctl", "-d", node, "--list-ctrls").lines().filter(line -> line.contains("value="))
                        .forEach(line -> values.put(node + " " + line.strip().split(" ")[0],
                                line.replaceAll(".*(value=\\S+).*", "$1")));
            }
        }
        return new SystemState(values, List.of());
    }
}

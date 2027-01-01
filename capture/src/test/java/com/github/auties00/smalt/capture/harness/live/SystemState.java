package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * The state of the machine's sound devices and cameras that a session must leave as it was, read by the system's own
 * tools: volumes, mutes, defaults, formats and camera controls.
 *
 * @param values each value by its name
 * @param players the processes whose sound is audible now, without this one and those it started; macOS does not tell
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

    /** Returns whether the system hears a process play right now; macOS does not tell, and yes stands for that. */
    static boolean plays(long process) throws IOException, InterruptedException {
        return switch (Platform.current()) {
            case WINDOWS -> audible(readWindows()).contains(process);
            case LINUX -> streams().containsValue(process);
            default -> true;
        };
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
    private static Map<String, Object> readWindows() throws IOException, InterruptedException {
        var text = run("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script("windows-audio-state.ps1").toString());
        return (Map<String, Object>) Json.parse(text.substring(text.indexOf('{')).strip());
    }

    @SuppressWarnings("unchecked")
    private static List<Long> audible(Map<String, Object> state) {
        return ((List<Object>) state.get("streams")).stream()
                .map(stream -> Long.parseLong(((Map<String, Object>) stream).get("pid").toString())).toList();
    }

    @SuppressWarnings("unchecked")
    private static SystemState windows() throws IOException, InterruptedException {
        var state = readWindows();
        var values = new TreeMap<String, String>();
        for (var entry : (List<Object>) state.get("devices")) {
            var device = (Map<String, Object>) entry;
            for (var key : List.of("defaults", "volume", "muted", "rate", "channels", "bits")) {
                values.put(device.get("name") + " " + device.get("direction") + " " + key, String.valueOf(device.get(key)));
            }
        }
        return new SystemState(values, foreign(audible(state)));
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
                controls(run("v4l2-ctl", "-d", node, "--list-ctrls")).forEach((name, value) -> values.put(node + " "
                        + name, value));
            }
        }
        return new SystemState(values, foreign(streams().values().stream().toList()));
    }

    /**
     * Returns the controls of a camera that a program can write, each with its value. One that the camera sets by itself, as
     * the gain while the automatic gain is on, has none: V4L2 marks it {@code inactive} and {@code volatile} for as long as
     * it is. A session that ends the automatic mode changes the control of the mode, and this one gets a value.
     *
     * @param listed what {@code v4l2-ctl --list-ctrls} prints
     * @return the values by their names
     */
    static Map<String, String> controls(String listed) {
        var values = new TreeMap<String, String>();
        // what no program can write, the camera itself changes
        listed.lines().filter(line -> line.contains("value=") && !line.contains("read-only")).forEach(line -> {
            var flags = List.of(line.replaceAll(".*flags=|^((?!flags=).)*$", "").split(", "));
            values.put(line.strip().split(" ")[0], flags.contains("inactive") && flags.contains("volatile") ? "automatic"
                    : line.replaceAll(".*(value=\\S+).*", "$1"));
        });
        return values;
    }

    /** Returns a control of a camera as the kernel has it, or as the session says where its name there is another. */
    static CameraControls.State control(String node, CameraControl control, CameraControls session) throws CaptureException {
        var name = control.name().toLowerCase(java.util.Locale.ROOT);
        try {
            var listed = run("v4l2-ctl", "-d", node, "--list-ctrls");
            var line = listed.lines().filter(found -> found.strip().startsWith(name + " ")).findFirst();
            if (line.isEmpty()) {
                return session.get(control);
            }
            return new CameraControls.State(OptionalLong.of(Long.parseLong(line.get().replaceAll(".* value=(-?\\d+).*", "$1"))),
                    "automatic".equals(controls(listed).get(name)) || "value=1".equals(controls(listed).get(name + "_automatic")));
        } catch (IOException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Returns the streams that play on the sound server of Linux: their numbers and their processes. */
    @SuppressWarnings("unchecked")
    static Map<String, Long> streams() throws IOException, InterruptedException {
        var streams = new TreeMap<String, Long>();
        for (var item : (List<Object>) Json.parse(run("pactl", "-f", "json", "list", "sink-inputs"))) {
            var stream = (Map<String, Object>) item;
            var process = ((Map<String, Object>) stream.get("properties")).get("application.process.id");
            if (!Boolean.TRUE.equals(stream.get("corked"))) {
                streams.put(stream.get("index").toString(), process == null ? -1 : Long.parseLong(process.toString()));
            }
        }
        return streams;
    }

    /** Leaves out this process and those it started. */
    private static List<Long> foreign(List<Long> processes) {
        return processes.stream().filter(process -> process != ProcessHandle.current().pid()
                && ProcessHandle.current().descendants().noneMatch(child -> child.pid() == process)).toList();
    }
}

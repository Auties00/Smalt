package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.meter.Noise;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.capture.internal.macos.TapTrace;
import com.github.auties00.smalt.testkit.Skip;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;

/**
 * The virtual cable the live checks play through: what is played to its output comes out of its input, unheard.
 *
 * @param output its output
 * @param input its input
 */
record LiveAudio(AudioDevice.Output output, AudioDevice.Input input) {
    /**
     * The largest sample of the test sound: quiet, should somebody listen to the cable, and 60 dB above the step of
     * 16-bit samples.
     */
    static final double AMPLITUDE = 0.03;

    /** What keeps other runs of the live checks off this machine. */
    private static FileLock machine;

    /** The rate the cables run at. */
    static final int RATE = 48_000;

    /** Skips the case unless the live checks were asked for: they open devices and windows. */
    static void requireLive() {
        Skip.unless(Boolean.parseBoolean(Skip.setting("smalt.harness.live", "SMALT_HARNESS_LIVE")), "opt-in:capture-live",
                "set -Dsmalt.harness.live=true to play through a virtual cable and show a test window");
        waitForMachine();
    }

    /** Waits until no other run of the live checks has this machine's cable and screen; this JVM has them until it ends. */
    private static synchronized void waitForMachine() {
        if (machine != null) {
            return;
        }
        try {
            var directory = Files.createDirectories(Path.of(System.getProperty("user.home"), ".smalt"));
            machine = FileChannel.open(directory.resolve("capture-live.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).lock();
        } catch (IOException failure) {
            throw new IllegalStateException("cannot reserve the machine for the live checks", failure);
        }
    }

    /**
     * Skips the case unless it runs on a machine of CI that may be changed: defaults, devices and services. The two
     * conditions together keep it off a PC in use.
     */
    static void requireChangeable() {
        requireLive();
        Skip.unless("true".equals(System.getenv("GITHUB_ACTIONS"))
                    && "true".equals(System.getenv("SMALT_HARNESS_CHANGES_DEVICES")), "opt-in:changes-devices",
                "it changes the devices of the machine, which only a CI job lets it");
    }

    /** Returns the cable, or skips the case without one. */
    static LiveAudio cable() throws CaptureException {
        requireLive();
        if (Platform.current() == Platform.MACOS) {
            TapTrace.on();
        }
        var setting = Skip.setting("smalt.test.audioLoopback", "SMALT_TEST_AUDIO_LOOPBACK");
        var names = (setting.isBlank() && Platform.current() == Platform.WINDOWS ? "CABLE Input|CABLE Output" : setting).split("\\|");
        Skip.unlessDevice(names.length == 2, "audio-loopback", "no virtual cable: set SMALT_TEST_AUDIO_LOOPBACK");
        var output = find(AudioDevices.outputs(), names[0]);
        var input = find(AudioDevices.inputs(), names[1]);
        Skip.unlessDevice(output != null && input != null, "audio-loopback", "no virtual cable " + String.join("|", names));
        return new LiveAudio(output, input);
    }

    private static <D extends AudioDevice> D find(List<D> devices, String name) {
        return devices.stream().filter(device -> device.name().contains(name) || device.id().equals(name)).findFirst().orElse(null);
    }

    /** Returns the second virtual output, or skips the case without one. */
    AudioDevice.Output second() throws CaptureException {
        var wanted = switch (Platform.current()) {
            case WINDOWS -> "CABLE In 16";
            case MACOS -> "BlackHole 16ch";
            default -> "smalt-second";
        };
        var found = AudioDevices.outputs().stream().filter(other -> other.name().startsWith(wanted)
                && !other.id().equals(output.id())).findFirst();
        Skip.unlessDevice(found.isPresent(), "second-output", "no second virtual output " + wanted);
        return found.get();
    }

    /**
     * What is added to the seeds of the sounds: a device may still hold the end of the last run's sound, which must not
     * pass for this one's. {@code smalt.harness.seed} repeats a run, whose seed the report names.
     */
    static final long SEED = Long.parseLong(Optional.of(Skip.setting("smalt.harness.seed", "SMALT_HARNESS_SEED"))
            .filter(setting -> !setting.isBlank()).orElse(Long.toString(ProcessHandle.current().pid() * 10_000)));

    /** Returns the test sound of a number. */
    static float[][] sound(int number, int seconds) {
        return Noise.of(SEED + number, seconds * RATE, AMPLITUDE);
    }

    /** Skips the case while another program plays: its sound would be in what the case judges. */
    static void requireQuiet(SystemState state) {
        Skip.unless(state.players().isEmpty(), "env:sound-playing", "processes " + state.players()
                + " play sound, which the recording would hold too");
    }

    /** Returns the input a virtual output is heard on, or {@code null}: only the systems with two cables have a second one. */
    static AudioDevice.Input heardOn(AudioDevice.Output output) throws CaptureException {
        return switch (Platform.current()) {
            case MACOS -> AudioDevices.inputs().stream().filter(input -> input.name().equals(output.name())).findFirst().orElse(null);
            case LINUX -> AudioDevices.inputs().stream().filter(input -> input.id().equals(output.id() + ".monitor")).findFirst().orElse(null);
            default -> null;
        };
    }

    /** Starts a player of the test sound, or skips the case where Java Sound has no such output. */
    SoundTool player(float[][] sound) throws IOException, InterruptedException {
        return SoundTool.player(output, sound, RATE);
    }

    /** Starts the second recorder. */
    SoundTool recorder() throws IOException, InterruptedException {
        return SoundTool.recorder(input, RATE);
    }
}

package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Plays and records the test sound through the JDK's own Java Sound in a process of its own: the player and the second
 * recorder that owe nothing to Smalt. The sound passes in a file of 16-bit samples, which the player deletes at once.
 */
final class SoundTool extends Child implements SoundLine {
    private static final String NAME = "SmaltHarnessSound";

    private static final String SOURCE = """
            import javax.sound.sampled.*;
            import java.nio.file.*;
            public class SmaltHarnessSound {
                static volatile boolean stop;
                static volatile String next;
                static volatile Thread owner;
                static volatile int position;
                static DataLine open(String name, DataLine.Info info, AudioFormat format) throws Exception {
                    Mixer.Info found = null;
                    var names = new StringBuilder();
                    for (var mixer : AudioSystem.getMixerInfo()) {
                        names.append(mixer.getName()).append(" | ");
                        if (found == null && mixer.getName().startsWith(name) && AudioSystem.getMixer(mixer).isLineSupported(info)) found = mixer;
                    }
                    if (found == null) { System.out.println("MISSING " + name + " among " + names); System.exit(2); }
                    var line = (DataLine) AudioSystem.getMixer(found).getLine(info);
                    if (line instanceof SourceDataLine target) target.open(format, info.getMaxBufferSize()); else ((TargetDataLine) line).open(format, info.getMaxBufferSize());
                    return line;
                }
                /** Plays from a place of the sound on, until another thread plays instead. */
                static void play(SourceDataLine target, byte[] bytes, int from, DataLine.Info info, AudioFormat format) {
                    // the line starts full
                    position = from + target.write(bytes, from, Math.min(bytes.length - from, target.getBufferSize()));
                    target.start();
                    System.out.println("PLAYING"); System.out.flush();
                    while (!stop && owner == Thread.currentThread() && position < bytes.length) {
                        if (next != null) {
                            // goes on on another output, as an application does that follows the default one
                            target.stop();
                            target.close();
                            try { target = (SourceDataLine) open(next, info, format); } catch (Exception e) { System.out.println("LOST " + e); System.exit(2); }
                            next = null;
                            target.start();
                            System.out.println("MOVED"); System.out.flush();
                        }
                        position += target.write(bytes, position, Math.min(1920, bytes.length - position));
                    }
                }
                static void own(Runnable work) { owner = new Thread(work); owner.setPriority(Thread.MAX_PRIORITY); owner.start(); }
                public static void main(String[] a) throws Exception {
                    var format = new AudioFormat(Float.parseFloat(a[3]), 16, 2, true, false);
                    var play = a[0].equals("play");
                    var type = play ? SourceDataLine.class : TargetDataLine.class;
                    // half a second, so that a busy machine does not starve the line
                    var info = new DataLine.Info(type, format, (int) (Float.parseFloat(a[3]) / 2) * 4);
                    var line = open(a[1], info, format);
                    var bytes = play ? Files.readAllBytes(Path.of(a[2])) : null;
                    if (play) Files.delete(Path.of(a[2]));
                    var out = play ? null : new java.io.ByteArrayOutputStream();
                    Runnable work = () -> {
                        if (play) {
                            play((SourceDataLine) line, bytes, 0, info, format);
                        } else {
                            line.start();
                            System.out.println("RECORDING"); System.out.flush();
                            var part = new byte[1920];
                            while (!stop) out.write(part, 0, ((TargetDataLine) line).read(part, 0, part.length));
                        }
                    };
                    System.out.println("READY"); System.out.flush();
                    var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                    for (var said = in.readLine(); said != null && !said.equals("STOP"); said = in.readLine()) if (said.equals("GO")) own(work); else if (said.startsWith("MOVE ")) next = said.substring(5);
                    // the old line may hang in a write for ever, so another thread plays on from its place
                    else if (said.startsWith("REOPEN ")) { var name = said.substring(7); own(() -> { try { play((SourceDataLine) open(name, info, format), bytes, position / 4 * 4, info, format); } catch (Exception e) { System.out.println("LOST " + e); System.out.flush(); } }); }
                    stop = true;
                    line.stop();
                    line.close();
                    if (owner != null) owner.join(2000);
                    if (!play) { System.out.println("RECORDED " + java.util.Base64.getEncoder().encodeToString(out.toByteArray())); System.out.flush(); }
                    System.exit(0);
                }
            }
            """;

    private final Path file;

    private final boolean playing;

    private SoundTool(String mode, AudioDevice device, Path file, int rate) throws IOException {
        super(NAME, SOURCE, List.of(), List.of(mode, javaName(device), file.toString(), Integer.toString(rate)),
                Platform.current() != Platform.LINUX || !device.id().startsWith("pulse:") ? Map.of()
                        : Map.of(mode.equals("play") ? "PULSE_SINK" : "PULSE_SOURCE", device.id().substring("pulse:".length())));
        this.file = file;
        this.playing = mode.equals("play");
    }

    /**
     * Prepares a player, which starts with {@link #go}.
     *
     * @param device the output
     * @param sound two channels
     * @param rate their rate
     * @return the player, ready
     */
    static SoundTool player(AudioDevice device, float[][] sound, int rate) throws IOException, InterruptedException {
        var file = file();
        Files.write(file, bytes(sound));
        return ready(new SoundTool("play", device, file, rate));
    }

    /**
     * Prepares a recorder, which starts with {@link #go}.
     *
     * @param device the input
     * @param rate the rate to record at
     * @return the recorder, ready
     */
    static SoundTool recorder(AudioDevice device, int rate) throws IOException, InterruptedException {
        return ready(new SoundTool("record", device, file(), rate));
    }

    /** Returns the 16-bit samples of a sound of two channels. */
    static byte[] bytes(float[][] sound) {
        var bytes = ByteBuffer.allocate(sound[0].length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (var frame = 0; frame < sound[0].length; frame++) {
            bytes.putShort((short) Math.round(sound[0][frame] * 32768)).putShort((short) Math.round(sound[1][frame] * 32768));
        }
        return bytes.array();
    }

    /** Returns the two channels of 16-bit samples. */
    static float[][] channels(byte[] samples) {
        var bytes = ByteBuffer.wrap(samples).order(ByteOrder.LITTLE_ENDIAN);
        var sound = new float[2][samples.length / 4];
        for (var frame = 0; frame < sound[0].length; frame++) {
            sound[0][frame] = bytes.getShort() / 32768f;
            sound[1][frame] = bytes.getShort() / 32768f;
        }
        return sound;
    }

    private static Path file() throws IOException {
        return Files.createTempFile(Files.createDirectories(Scratch.directory("capture-harness")), "sound", ".raw");
    }

    private static SoundTool ready(SoundTool tool) throws InterruptedException {
        try {
            tool.await("READY", 60);
            return tool;
        } catch (IllegalStateException | InterruptedException failure) {
            tool.close();
            throw failure;
        }
    }

    @Override
    public void go() throws IOException, InterruptedException {
        say("GO");
        await(playing ? "PLAYING" : "RECORDING", 10);
    }

    /** {@return the name Java Sound has for a device; on Linux it has one for the server, whose device the environment names} */
    static String javaName(AudioDevice device) {
        return Platform.current() == Platform.LINUX ? "default" : device.name();
    }

    /** Has a player go on on another output. */
    void move(AudioDevice.Output device) throws IOException, InterruptedException {
        if (Platform.current() == Platform.LINUX) {
            // the server moves the stream, as a mixer has it do
            for (var stream : SystemState.streams().entrySet()) {
                if (stream.getValue() == handle().pid()) {
                    SystemState.run("pactl", "move-sink-input", stream.getKey(), device.id().substring("pulse:".length()));
                }
            }
            return;
        }
        say("MOVE " + javaName(device));
        await("MOVED", 10);
    }

    /** Has a player open its output again, as an application does whose output went away, and play on from its place. */
    void reopen(AudioDevice.Output device) throws IOException, InterruptedException {
        say("REOPEN " + javaName(device));
        await("PLAYING", 10);
    }

    @Override
    public float[][] recorded() throws IOException, InterruptedException {
        say("STOP");
        // through the pipe: what was recorded never reaches the disk
        return channels(Base64.getDecoder().decode(await("RECORDED", 10)));
    }

    @Override
    public void close() throws InterruptedException {
        super.close();
        try {
            Files.deleteIfExists(file);
        } catch (IOException held) {
            file.toFile().deleteOnExit();
        }
    }
}

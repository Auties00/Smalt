package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The room of a virtual call, a Java Sound program of its own: what comes out of the loudspeaker goes to the microphone
 * at half the level, beside the near voice. It passes on what it hears, so the echo always comes after its sound; two
 * players started together would not keep that order.
 */
final class RoomTool extends Child {
    private static final String SOURCE = """
            import javax.sound.sampled.*;
            import java.nio.*;
            import java.nio.file.*;
            public class SmaltHarnessRoom {
                static DataLine open(String name, Class<?> type, AudioFormat format, int bytes) throws Exception {
                    for (var mixer : AudioSystem.getMixerInfo()) {
                        var info = new DataLine.Info(type, format);
                        if (!mixer.getName().startsWith(name) || !AudioSystem.getMixer(mixer).isLineSupported(info)) continue;
                        var line = (DataLine) AudioSystem.getMixer(mixer).getLine(info);
                        if (line instanceof SourceDataLine target) target.open(format, bytes); else ((TargetDataLine) line).open(format, bytes);
                        return line;
                    }
                    throw new IllegalStateException("no " + name);
                }
                public static void main(String[] a) throws Exception {
                    int rate = Integer.parseInt(a[2]), block = rate / 100 * 4;
                    var format = new AudioFormat(rate, 16, 2, true, false);
                    var near = ByteBuffer.wrap(Files.readAllBytes(Path.of(a[3]))).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                    Files.delete(Path.of(a[3]));
                    var ear = (TargetDataLine) open(a[0], TargetDataLine.class, format, 10 * block);
                    var mouth = (SourceDataLine) open(a[1], SourceDataLine.class, format, 10 * block);
                    // the sound on its way: enough for the turns of the two devices
                    mouth.write(new byte[4 * block], 0, 4 * block);
                    ear.start();
                    mouth.start();
                    System.out.println("READY"); System.out.flush();
                    var worker = new Thread(() -> {
                        var bytes = new byte[block];
                        var part = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                        // the call begins with the first sound of the loudspeaker
                        var begun = false;
                        while (true) {
                            ear.read(bytes, 0, block);
                            for (var at = 0; at < part.capacity(); at++) {
                                begun |= Math.abs(part.get(at)) > 300;
                                var voice = begun && near.hasRemaining() ? near.get() : 0;
                                part.put(at, (short) Math.clamp(part.get(at) / 2 + voice, -32768, 32767));
                            }
                            mouth.write(bytes, 0, block);
                        }
                    });
                    worker.setDaemon(true);
                    worker.setPriority(Thread.MAX_PRIORITY);
                    worker.start();
                    while (System.in.read() >= 0) { }
                    System.exit(0);
                }
            }
            """;

    private RoomTool(AudioDevice.Input ear, AudioDevice.Output mouth, Path near, int rate) throws IOException {
        super("SmaltHarnessRoom", SOURCE, List.of(), List.of(SoundTool.javaName(ear), SoundTool.javaName(mouth), Integer.toString(rate),
                near.toString()), Platform.current() != Platform.LINUX ? Map.of()
                : Map.of("PULSE_SOURCE", ear.id().substring("pulse:".length()), "PULSE_SINK", mouth.id().substring("pulse:".length())));
    }

    /**
     * Opens the room, which passes on what it hears at once.
     *
     * @param ear where the loudspeaker is heard
     * @param mouth the output the microphone hears
     * @param near the near voice, from the first sound of the loudspeaker on
     * @param rate the rate
     * @return the room
     */
    static RoomTool open(AudioDevice.Input ear, AudioDevice.Output mouth, float[] near, int rate) throws IOException, InterruptedException {
        var file = Files.createTempFile(Files.createDirectories(Scratch.directory("capture-harness")), "near", ".pcm");
        Files.write(file, SoundTool.bytes(new float[][]{near, near}));
        var room = new RoomTool(ear, mouth, file, rate);
        room.await("READY", 60);
        return room;
    }
}

package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioDevice;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.ByteArrayOutputStream;

/**
 * Plays or records the test sound through the JDK's Java Sound in this process, for the cases that need the sound to be
 * this process's own: an exclusive session on macOS keeps every other process off its device.
 */
final class OwnSound implements SoundLine {
    private final DataLine line;

    /** What is played, or {@code null} for a recorder. */
    private final byte[] sound;

    private final ByteArrayOutputStream recorded = new ByteArrayOutputStream();

    private volatile boolean stop;

    private Thread thread;

    private OwnSound(DataLine line, byte[] sound) {
        this.line = line;
        this.sound = sound;
    }

    /**
     * Prepares a player or a recorder, which starts with {@link #go}.
     *
     * @param device the device
     * @param sound the two channels to play, or {@code null} to record
     * @param rate the rate
     * @return the line, open
     */
    static OwnSound open(AudioDevice device, float[][] sound, int rate) throws LineUnavailableException {
        var format = new AudioFormat(rate, 16, 2, true, false);
        // half a second, as SoundTool's
        var info = new DataLine.Info(sound == null ? TargetDataLine.class : SourceDataLine.class, format, rate / 2 * 4);
        for (var mixer : AudioSystem.getMixerInfo()) {
            if (mixer.getName().startsWith(SoundTool.javaName(device)) && AudioSystem.getMixer(mixer).isLineSupported(info)) {
                var line = (DataLine) AudioSystem.getMixer(mixer).getLine(info);
                if (line instanceof SourceDataLine target) {
                    target.open(format, info.getMaxBufferSize());
                } else {
                    ((TargetDataLine) line).open(format, info.getMaxBufferSize());
                }
                return new OwnSound(line, sound == null ? null : SoundTool.bytes(sound));
            }
        }
        throw new IllegalStateException("Java Sound has no " + device.name());
    }

    @Override
    public void go() {
        thread = Thread.ofPlatform().daemon().priority(Thread.MAX_PRIORITY).name("own-sound").start(() -> {
            if (sound == null) {
                line.start();
                var part = new byte[1920];
                while (!stop) {
                    recorded.write(part, 0, ((TargetDataLine) line).read(part, 0, part.length));
                }
                return;
            }
            var target = (SourceDataLine) line;
            // the line starts full
            var at = target.write(sound, 0, Math.min(sound.length, target.getBufferSize()));
            target.start();
            while (!stop && at < sound.length) {
                at += target.write(sound, at, Math.min(1920, sound.length - at));
            }
        });
    }

    @Override
    public float[][] recorded() throws InterruptedException {
        close();
        return SoundTool.channels(recorded.toByteArray());
    }

    @Override
    public ProcessHandle handle() {
        return ProcessHandle.current();
    }

    @Override
    public void close() throws InterruptedException {
        stop = true;
        line.stop();
        line.close();
        if (thread != null) {
            thread.join(2_000);
        }
    }
}

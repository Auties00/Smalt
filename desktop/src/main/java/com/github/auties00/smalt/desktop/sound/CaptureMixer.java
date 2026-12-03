package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.capture.audio.AudioDevice;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Control;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.LineEvent;
import javax.sound.sampled.LineListener;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.TargetDataLine;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * The Java Sound mixer of one capture device: no source lines, and {@link TargetDataLine}s that record the device
 * through {@code smalt-capture} sessions.
 *
 * <p>Every {@link #getLine(Line.Info)} returns a new line with its own session, so several lines may record the
 * device at once in different formats, as the operating system's shared mode allows. The mixer's own open state
 * only frames its events: lines open without it, and {@link #close()} closes the lines open on it.
 *
 * <p>This class is thread-safe.
 */
final class CaptureMixer implements Mixer {
    /**
     * The lowest sample rate a line records at, in hertz.
     */
    static final int MIN_RATE = 1_000;

    /**
     * The highest sample rate a line records at, in hertz.
     */
    static final int MAX_RATE = 768_000;

    /**
     * The highest channel count a line records.
     */
    static final int MAX_CHANNELS = 32;

    /**
     * The info.
     */
    private final CaptureMixerInfo info;

    /**
     * The device as it was last listed.
     */
    private volatile AudioDevice device;

    /**
     * The open lines.
     */
    private final Set<CaptureLine> lines = new CopyOnWriteArraySet<>();

    /**
     * The listeners of the mixer's events.
     */
    private final List<LineListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * Whether the mixer is open.
     */
    private volatile boolean open;

    /**
     * Constructs the mixer.
     *
     * @param info the description of the mixer
     * @param device the device as listed
     */
    CaptureMixer(CaptureMixerInfo info, AudioDevice device) {
        this.info = info;
        this.device = device;
    }

    /**
     * Records the device as it was listed again, with its current formats.
     *
     * @param device the device as listed now
     */
    void update(AudioDevice device) {
        this.device = device;
    }

    /**
     * {@return the info of the device's mixer}
     */
    CaptureMixerInfo info() {
        return info;
    }

    /**
     * Returns the default format of the lines: 16-bit signed little-endian PCM at the device's own rate and channel
     * count, as last listed.
     *
     * @return the format, with an unspecified rate and channel count when the platform reports no format
     */
    AudioFormat defaultFormat() {
        var formats = device.formats();
        if (formats.isEmpty()) {
            return new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, AudioSystem.NOT_SPECIFIED, 16,
                    AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, false);
        }
        var native_ = formats.getFirst();
        var channels = Math.min(native_.channels(), MAX_CHANNELS);
        return new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, native_.sampleRate(), 16, channels, channels * 2,
                native_.sampleRate(), false);
    }

    /**
     * Returns the formats a line records in.
     *
     * @return the default format, then each encoding and sample size of {@link SampledAudio} at an unspecified rate
     * and channel count
     */
    private AudioFormat[] formats() {
        var result = new ArrayList<AudioFormat>();
        result.add(defaultFormat());
        for (var bigEndian : new boolean[]{false, true}) {
            for (var bits : new int[]{16, 24, 32}) {
                result.add(any(AudioFormat.Encoding.PCM_SIGNED, bits, bigEndian));
            }
            for (var bits : new int[]{32, 64}) {
                result.add(any(AudioFormat.Encoding.PCM_FLOAT, bits, bigEndian));
            }
        }
        result.add(any(AudioFormat.Encoding.PCM_SIGNED, 8, false));
        result.add(any(AudioFormat.Encoding.PCM_UNSIGNED, 8, false));
        result.add(any(AudioFormat.Encoding.ULAW, 8, false));
        result.add(any(AudioFormat.Encoding.ALAW, 8, false));
        return result.toArray(AudioFormat[]::new);
    }

    /**
     * Returns a format of an encoding and sample size at any rate and channel count.
     *
     * @param encoding the sample encoding
     * @param bits the sample size
     * @param bigEndian whether multi-byte samples are big-endian
     * @return the format
     */
    private static AudioFormat any(AudioFormat.Encoding encoding, int bits, boolean bigEndian) {
        return new AudioFormat(encoding, AudioSystem.NOT_SPECIFIED, bits, AudioSystem.NOT_SPECIFIED,
                AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, bigEndian);
    }

    /**
     * Returns whether a line records in a format.
     *
     * @param format the format, whose rate and channel count may be unspecified
     * @return {@code true} for an encoding and sample size of {@link SampledAudio}, a whole rate from
     * {@link #MIN_RATE} to {@link #MAX_RATE}, a channel count from 1 to {@link #MAX_CHANNELS} and a frame of
     * {@code channels * ceil(bits / 8)} bytes, each unless unspecified
     */
    static boolean records(AudioFormat format) {
        var rate = format.getSampleRate();
        if (rate != AudioSystem.NOT_SPECIFIED && (rate < MIN_RATE || rate > MAX_RATE || rate != Math.rint(rate))) {
            return false;
        }
        var channels = format.getChannels();
        if (channels == AudioSystem.NOT_SPECIFIED) {
            var probe = new AudioFormat(format.getEncoding(), MIN_RATE, format.getSampleSizeInBits(), 1,
                    AudioSystem.NOT_SPECIFIED, MIN_RATE, format.isBigEndian());
            return format.getFrameSize() == AudioSystem.NOT_SPECIFIED && SampledAudio.isSupported(probe);
        }
        return channels >= 1 && channels <= MAX_CHANNELS && SampledAudio.isSupported(format);
    }

    @Override
    public Mixer.Info getMixerInfo() {
        return info;
    }

    @Override
    public Line.Info[] getSourceLineInfo() {
        return new Line.Info[0];
    }

    @Override
    public Line.Info[] getTargetLineInfo() {
        return new Line.Info[]{lineInfo()};
    }

    /**
     * Returns the info of the target lines.
     *
     * @return a {@link DataLine.Info} of {@link TargetDataLine} with the formats a line records in
     */
    DataLine.Info lineInfo() {
        return new DataLine.Info(TargetDataLine.class, formats(), AudioSystem.NOT_SPECIFIED,
                AudioSystem.NOT_SPECIFIED);
    }

    @Override
    public Line.Info[] getSourceLineInfo(Line.Info info) {
        Objects.requireNonNull(info, "info");
        return new Line.Info[0];
    }

    @Override
    public Line.Info[] getTargetLineInfo(Line.Info info) {
        Objects.requireNonNull(info, "info");
        return isLineSupported(info) ? getTargetLineInfo() : new Line.Info[0];
    }

    @Override
    public boolean isLineSupported(Line.Info info) {
        Objects.requireNonNull(info, "info");
        return info.matches(lineInfo());
    }

    /**
     * {@inheritDoc}
     *
     * <p>The line's format is the first fully specified format of a {@link DataLine.Info} that a line records in,
     * or else the default format.
     */
    @Override
    public Line getLine(Line.Info info) {
        if (!isLineSupported(info)) {
            throw new IllegalArgumentException("unsupported line " + info);
        }
        var format = defaultFormat();
        if (info instanceof DataLine.Info data) {
            for (var requested : data.getFormats()) {
                if (requested.getSampleRate() != AudioSystem.NOT_SPECIFIED
                        && requested.getChannels() != AudioSystem.NOT_SPECIFIED && records(requested)) {
                    format = requested;
                    break;
                }
            }
        }
        return new CaptureLine(this, format);
    }

    /**
     * {@inheritDoc}
     *
     * @return {@link AudioSystem#NOT_SPECIFIED} for a {@link TargetDataLine}, of which any number may record, and
     * {@code 0} for other lines
     */
    @Override
    public int getMaxLines(Line.Info info) {
        return isLineSupported(info) ? AudioSystem.NOT_SPECIFIED : 0;
    }

    @Override
    public Line[] getSourceLines() {
        return new Line[0];
    }

    @Override
    public Line[] getTargetLines() {
        return lines.toArray(Line[]::new);
    }

    /**
     * Records that a line of this mixer opened.
     *
     * @param line the line that opened
     */
    void opened(CaptureLine line) {
        lines.add(line);
    }

    /**
     * Records that a line of this mixer closed.
     *
     * @param line the line that closed
     */
    void closed(CaptureLine line) {
        lines.remove(line);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException always: the lines record independently
     */
    @Override
    public void synchronize(Line[] lines, boolean maintainSync) {
        throw new IllegalArgumentException("the lines of a Smalt mixer cannot be synchronized");
    }

    @Override
    public void unsynchronize(Line[] lines) {
        throw new IllegalArgumentException("the lines of a Smalt mixer are not synchronized");
    }

    @Override
    public boolean isSynchronizationSupported(Line[] lines, boolean maintainSync) {
        return false;
    }

    @Override
    public Line.Info getLineInfo() {
        return new Line.Info(Mixer.class);
    }

    @Override
    public void open() {
        if (open) {
            return;
        }
        open = true;
        fire(LineEvent.Type.OPEN);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The lines open on the mixer are closed too.
     */
    @Override
    public void close() {
        for (var line : lines) {
            line.close();
        }
        if (!open) {
            return;
        }
        open = false;
        fire(LineEvent.Type.CLOSE);
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public Control[] getControls() {
        return new Control[0];
    }

    @Override
    public boolean isControlSupported(Control.Type control) {
        return false;
    }

    @Override
    public Control getControl(Control.Type control) {
        throw new IllegalArgumentException("unsupported control " + control);
    }

    @Override
    public void addLineListener(LineListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public void removeLineListener(LineListener listener) {
        listeners.remove(listener);
    }

    /**
     * Sends an event of the mixer to its listeners.
     *
     * @param type the event type
     */
    private void fire(LineEvent.Type type) {
        var event = new LineEvent(this, type, AudioSystem.NOT_SPECIFIED);
        for (var listener : listeners) {
            listener.update(event);
        }
    }

    @Override
    public String toString() {
        return "Smalt mixer " + info.getName();
    }
}

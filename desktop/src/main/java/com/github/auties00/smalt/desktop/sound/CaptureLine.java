package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Control;
import javax.sound.sampled.Line;
import javax.sound.sampled.LineEvent;
import javax.sound.sampled.LineListener;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A {@link TargetDataLine} that records a capture device through an {@code smalt-capture} session.
 *
 * <p>Opening the line opens the session, at the line format's rate and channel count (the device's own when
 * unspecified), and starts a thread that reads the session. While the line runs, that thread converts each period
 * of the device's audio to the line's format and appends it to the line's buffer, dropping the oldest frames when
 * the buffer is full; while it is stopped, the device's audio is discarded, so the buffer holds only audio captured
 * while the line ran. {@link #read(byte[], int, int)} takes frames from the buffer, waiting for them while the line
 * runs. The frame position counts the frames captured while the line ran. A device that fails or is removed stops
 * the line, which then keeps the frames it holds.
 *
 * <p>This class is thread-safe.
 */
final class CaptureLine implements TargetDataLine {
    /**
     * The mixer of the line.
     */
    private final CaptureMixer mixer;

    /**
     * The listeners of the line's events.
     */
    private final List<LineListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * The lock of the state below, also the monitor that readers wait on.
     */
    private final Object lock = new Object();

    /**
     * The format: the default one until the line opens, then the format it records in.
     */
    private AudioFormat format;

    /**
     * The session, or {@code null} while the line is closed.
     */
    private AudioCaptureSession session;

    /**
     * The thread reading the session, or {@code null} while the line is closed.
     */
    private Thread pump;

    /**
     * The buffer of recorded bytes, a ring of whole frames, or {@code null} while the line is closed.
     */
    private byte[] buffer;

    /**
     * The index in {@link #buffer} of the oldest byte.
     */
    private int head;

    /**
     * The number of bytes in {@link #buffer}.
     */
    private int count;

    /**
     * Whether the line runs.
     */
    private boolean running;

    /**
     * Whether the session ended, because the device failed or was removed.
     */
    private boolean ended;

    /**
     * The number of frames captured while the line ran, since it opened.
     */
    private long frames;

    /**
     * Constructs a closed line.
     *
     * @param mixer the mixer of the line
     * @param format the default format, one {@link CaptureMixer#records(AudioFormat)} accepts
     */
    CaptureLine(CaptureMixer mixer, AudioFormat format) {
        this.mixer = mixer;
        this.format = format;
    }

    @Override
    public void open() throws LineUnavailableException {
        open(getFormat());
    }

    @Override
    public void open(AudioFormat format) throws LineUnavailableException {
        open(format, AudioSystem.NOT_SPECIFIED);
    }

    /**
     * {@inheritDoc}
     *
     * <p>An unspecified rate or channel count is the device's own. A buffer size of
     * {@link AudioSystem#NOT_SPECIFIED} gives a buffer of the session's queue, 200 ms; another size is the size of
     * the buffer, and sets the session's queue to its duration, kept from 20 ms to 10 seconds.
     *
     * @throws IllegalArgumentException if the line does not record in the format, or the buffer size is not
     * {@link AudioSystem#NOT_SPECIFIED} and not a positive number of whole frames
     * @throws IllegalStateException if the line is open in another format or buffer size
     * @throws LineUnavailableException if the device is no longer listed, or {@code smalt-capture} cannot open it
     */
    @Override
    public void open(AudioFormat format, int bufferSize) throws LineUnavailableException {
        Objects.requireNonNull(format, "format");
        if (!CaptureMixer.records(format)) {
            throw new IllegalArgumentException("unsupported format " + format);
        }
        synchronized (lock) {
            if (session != null) {
                if (this.format.matches(format)
                        && (bufferSize == AudioSystem.NOT_SPECIFIED || bufferSize == buffer.length)) {
                    return;
                }
                throw new IllegalStateException("the line is open in " + this.format);
            }
            var bytes = SampledAudio.containerBytes(format.getSampleSizeInBits());
            if (bufferSize != AudioSystem.NOT_SPECIFIED && (bufferSize <= 0
                    || format.getChannels() != AudioSystem.NOT_SPECIFIED
                    && bufferSize % (format.getChannels() * bytes) != 0)) {
                throw new IllegalArgumentException("buffer size " + bufferSize + " is not a number of whole frames");
            }
            var opened = openSession(format, bufferSize);
            var channels = opened.channels();
            var rate = opened.sampleRate();
            var frameSize = channels * bytes;
            if (bufferSize != AudioSystem.NOT_SPECIFIED && bufferSize % frameSize != 0) {
                opened.close();
                throw new IllegalArgumentException("buffer size " + bufferSize + " is not a number of whole frames");
            }
            this.format = new AudioFormat(format.getEncoding(), rate, format.getSampleSizeInBits(), channels,
                    frameSize, rate, format.isBigEndian());
            this.session = opened;
            this.buffer = new byte[Math.max(frameSize, bufferSize != AudioSystem.NOT_SPECIFIED ? bufferSize
                    : Math.multiplyExact(opened.bufferFrames(), frameSize))];
            this.head = 0;
            this.count = 0;
            this.frames = 0;
            this.running = false;
            this.ended = false;
            var recorded = this.format;
            this.pump = Thread.ofPlatform().daemon().name("smalt-capture-line").start(() -> pump(opened, recorded));
        }
        mixer.opened(this);
        fire(LineEvent.Type.OPEN);
    }

    /**
     * Opens the session of the line.
     *
     * @param format the requested format
     * @param bufferSize the requested buffer size in bytes, or {@link AudioSystem#NOT_SPECIFIED}
     * @return the session
     * @throws LineUnavailableException if the device is no longer listed or cannot be opened, or the thread is
     * interrupted while it waits for the device, whose interrupt status then stays set
     */
    private AudioCaptureSession openSession(AudioFormat format, int bufferSize) throws LineUnavailableException {
        var info = mixer.info();
        try {
            var device = CaptureMixers.device(info)
                    .orElseThrow(() -> new LineUnavailableException("the device " + info.getName()
                            + " is no longer present"));
            var options = AudioStreamOptions.builder();
            var rate = format.getSampleRate();
            if (rate != AudioSystem.NOT_SPECIFIED) {
                options.sampleRate(Math.round(rate));
            }
            if (format.getChannels() != AudioSystem.NOT_SPECIFIED) {
                options.channels(format.getChannels());
            }
            if (bufferSize != AudioSystem.NOT_SPECIFIED && format.getChannels() != AudioSystem.NOT_SPECIFIED) {
                var frameSize = format.getChannels() * SampledAudio.containerBytes(format.getSampleSizeInBits());
                var assumedRate = rate != AudioSystem.NOT_SPECIFIED ? rate : nativeRate(device);
                var micros = (long) Math.ceil((double) (bufferSize / frameSize) * 1_000_000 / assumedRate);
                options.bufferDuration(Duration.ofMillis(Math.clamp((micros + 999) / 1000,
                        2 * AudioStreamOptions.DEFAULT_PERIOD.toMillis(), 10_000)));
            }
            return info.loopback()
                    ? AudioDevices.openLoopback((AudioDevice.Output) device, options.build())
                    : AudioDevices.openCapture((AudioDevice.Input) device, options.build());
        } catch (CaptureException exception) {
            throw unavailable(info, exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw unavailable(info, exception);
        }
    }

    /**
     * Builds the failure of a line whose device was not opened.
     *
     * @param info the info of the device's mixer
     * @param cause why it was not opened
     * @return the failure
     */
    private static LineUnavailableException unavailable(CaptureMixerInfo info, Exception cause) {
        var unavailable = new LineUnavailableException("cannot open " + info.getName());
        unavailable.initCause(cause);
        return unavailable;
    }

    /**
     * Returns the rate a device runs at.
     *
     * @param device a listed input or output device
     * @return its current rate, or 48 kHz when the platform reports no format
     */
    private static float nativeRate(AudioDevice device) {
        return device.formats().isEmpty() ? 48_000 : device.formats().getFirst().sampleRate();
    }

    /**
     * Reads the session until it ends or closes, appending the audio captured while the line runs.
     *
     * @param session the open session of the line
     * @param format the format of the line
     */
    private void pump(AudioCaptureSession session, AudioFormat format) {
        var channels = format.getChannels();
        var period = session.periodFrames();
        var samples = new float[period * channels];
        var planes = new float[channels][period];
        var bytes = new byte[period * format.getFrameSize()];
        try {
            while (true) {
                var read = session.read(samples, 0, period);
                if (read < 0) {
                    break;
                }
                for (var i = 0; i < read; i++) {
                    for (var c = 0; c < channels; c++) {
                        planes[c][i] = samples[i * channels + c];
                    }
                }
                var length = SampledAudio.write(planes, 0, read, format, bytes, 0);
                if (!append(session, bytes, length, read)) {
                    break;
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (CaptureException exception) {
            // the device failed: the line stops below and keeps what it recorded
        } finally {
            end(session);
        }
    }

    /**
     * Appends converted audio to the buffer when the line runs, dropping the oldest frames that do not fit.
     *
     * @param session the session the audio comes from
     * @param bytes the converted frames
     * @param length the number of bytes
     * @param read the number of frames
     * @return {@code false} once the line no longer reads this session
     */
    private boolean append(AudioCaptureSession session, byte[] bytes, int length, int read) {
        synchronized (lock) {
            if (this.session != session) {
                return false;
            }
            if (!running) {
                return true;
            }
            frames += read;
            var capacity = buffer.length;
            var offset = Math.max(0, length - capacity);
            var copy = length - offset;
            var overflow = count + copy - capacity;
            if (overflow > 0) {
                head = (head + overflow) % capacity;
                count -= overflow;
            }
            var tail = (head + count) % capacity;
            var first = Math.min(copy, capacity - tail);
            System.arraycopy(bytes, offset, buffer, tail, first);
            System.arraycopy(bytes, offset + first, buffer, 0, copy - first);
            count += copy;
            lock.notifyAll();
            return true;
        }
    }

    /**
     * Stops the line once its session ended on its own; does nothing once the line no longer reads the session.
     *
     * @param session the session that ended
     */
    private void end(AudioCaptureSession session) {
        boolean stopped;
        synchronized (lock) {
            if (this.session != session) {
                return;
            }
            ended = true;
            stopped = running;
            running = false;
            lock.notifyAll();
        }
        if (stopped) {
            fire(LineEvent.Type.STOP);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>While the line runs, the call waits until {@code length} bytes have been recorded, the line stops or
     * closes, or the calling thread is interrupted (then it returns what it read, with the interrupt status set);
     * while it is stopped, it returns the bytes the buffer holds, up to {@code length}, without waiting.
     *
     * @throws IllegalArgumentException if {@code length} is not a number of whole frames or is negative
     * @throws ArrayIndexOutOfBoundsException if the range does not fit in {@code bytes}
     */
    @Override
    public int read(byte[] bytes, int offset, int length) {
        Objects.requireNonNull(bytes, "bytes");
        if (length < 0) {
            throw new IllegalArgumentException("negative length " + length);
        }
        if (offset < 0 || offset > bytes.length - length) {
            throw new ArrayIndexOutOfBoundsException("range " + offset + "+" + length + " of " + bytes.length);
        }
        synchronized (lock) {
            var frameSize = format.getFrameSize();
            if (frameSize != AudioSystem.NOT_SPECIFIED && length % frameSize != 0) {
                throw new IllegalArgumentException(length + " bytes are not whole frames of " + frameSize + " bytes");
            }
            var total = 0;
            while (total < length && buffer != null) {
                if (count > 0) {
                    var take = Math.min(count, length - total);
                    var first = Math.min(take, buffer.length - head);
                    System.arraycopy(buffer, head, bytes, offset + total, first);
                    System.arraycopy(buffer, 0, bytes, offset + total + first, take - first);
                    head = (head + take) % buffer.length;
                    count -= take;
                    total += take;
                    lock.notifyAll();
                } else if (running) {
                    try {
                        lock.wait();
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    break;
                }
            }
            return total;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>A closed line, or one whose device ended, does not start.
     */
    @Override
    public void start() {
        synchronized (lock) {
            if (session == null || ended || running) {
                return;
            }
            running = true;
        }
        fire(LineEvent.Type.START);
    }

    @Override
    public void stop() {
        synchronized (lock) {
            if (!running) {
                return;
            }
            running = false;
            lock.notifyAll();
        }
        fire(LineEvent.Type.STOP);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The call waits until a reader has taken every recorded byte, or the line stops or closes.
     */
    @Override
    public void drain() {
        synchronized (lock) {
            while (count > 0 && running) {
                try {
                    lock.wait();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @Override
    public void flush() {
        synchronized (lock) {
            head = 0;
            count = 0;
            lock.notifyAll();
        }
    }

    @Override
    public void close() {
        AudioCaptureSession closing;
        Thread reader;
        synchronized (lock) {
            if (session == null) {
                return;
            }
            closing = session;
            reader = pump;
            session = null;
            pump = null;
            buffer = null;
            count = 0;
            running = false;
            lock.notifyAll();
        }
        closing.close();
        try {
            reader.join();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        mixer.closed(this);
        fire(LineEvent.Type.CLOSE);
    }

    @Override
    public boolean isOpen() {
        synchronized (lock) {
            return session != null;
        }
    }

    @Override
    public boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    @Override
    public boolean isActive() {
        return isRunning();
    }

    @Override
    public AudioFormat getFormat() {
        synchronized (lock) {
            return format;
        }
    }

    /**
     * {@inheritDoc}
     *
     * @return the size of the buffer in bytes, or {@link AudioSystem#NOT_SPECIFIED} while the line is closed
     */
    @Override
    public int getBufferSize() {
        synchronized (lock) {
            return buffer == null ? AudioSystem.NOT_SPECIFIED : buffer.length;
        }
    }

    @Override
    public int available() {
        synchronized (lock) {
            return count;
        }
    }

    @Override
    public int getFramePosition() {
        return (int) getLongFramePosition();
    }

    @Override
    public long getLongFramePosition() {
        synchronized (lock) {
            return frames;
        }
    }

    @Override
    public long getMicrosecondPosition() {
        synchronized (lock) {
            var rate = format.getSampleRate();
            return rate == AudioSystem.NOT_SPECIFIED ? 0 : (long) (frames * 1_000_000.0 / rate);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @return {@link AudioSystem#NOT_SPECIFIED}: the line does not meter its level
     */
    @Override
    public float getLevel() {
        return AudioSystem.NOT_SPECIFIED;
    }

    @Override
    public Line.Info getLineInfo() {
        return mixer.lineInfo();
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
     * Sends an event of the line to its listeners.
     *
     * @param type the event type
     */
    private void fire(LineEvent.Type type) {
        var event = new LineEvent(this, type, getLongFramePosition());
        for (var listener : listeners) {
            listener.update(event);
        }
    }
}

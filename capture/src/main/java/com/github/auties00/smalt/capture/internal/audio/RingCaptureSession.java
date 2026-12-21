package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.exception.CaptureException;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Implements {@link AudioCaptureSession} over an {@link AudioRing} that a backend's
 * {@link DeviceEngine} fills.
 *
 * <p>The engine calls {@link #deliver(float[], int, long)} with each packet of interleaved float
 * frames in the session's format and the time the device captured its first frame, on the
 * {@link System#nanoTime()} clock. The session keeps the newest such anchor and derives the
 * capture time of any later frame from it at the session's rate, so the timestamps of the reads
 * follow the device's clock rather than the reader's scheduling. The engine's side neither blocks nor allocates.
 */
public final class RingCaptureSession implements AudioCaptureSession {
    /**
     * The handle of {@link #openNanos}.
     */
    private static final VarHandle OPEN_NANOS;

    static {
        try {
            OPEN_NANOS = MethodHandles.lookup().findVarHandle(RingCaptureSession.class, "openNanos", long.class);
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    /**
     * The captured device.
     */
    private final AudioDevice device;

    /**
     * The stream geometry.
     */
    private final StreamPlan plan;

    /**
     * The speaker layout of the delivered audio.
     */
    private final ChannelLayout layout;

    /**
     * The queue between the engine and the reader.
     */
    private final AudioRing ring;

    /**
     * The {@link System#nanoTime()} at which timestamp zero falls: when the session opened, moved back to
     * the capture of the first frame when the device delivers audio captured before that, or the origin
     * it was {@linkplain #alignTo(long) aligned to}.
     */
    private volatile long openNanos;

    /**
     * Whether timestamp zero was {@linkplain #alignTo(long) aligned} to another stream's origin, which
     * the first packet then leaves in place.
     */
    private volatile boolean aligned;

    /**
     * Whether the engine delivered a packet.
     */
    private volatile boolean delivered;

    /**
     * Whether {@link #close()} was called.
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * The buffer {@link #read()} returns.
     */
    private final AudioBuffer buffer;

    /**
     * The interleaved scratch of the reads, grown on demand.
     */
    private float[] scratch;

    /**
     * The engine, once attached.
     */
    private volatile DeviceEngine engine;

    /**
     * The device buffer latency the operating system granted, in nanoseconds.
     */
    private volatile long latencyNanos;

    /**
     * Receives the newest capture anchor of the ring: a stream position and the capture time of that frame; used by
     * the reader only.
     */
    private final long[] anchor = new long[2];

    /**
     * The capture time of the first frame of the last read, or {@link Long#MIN_VALUE}.
     */
    private volatile long lastCaptureNanos = Long.MIN_VALUE;

    /**
     * Whether an echo canceller of the operating system processes the audio, as the engine last saw it.
     */
    private volatile VoiceProcessingState voiceProcessing = VoiceProcessingState.OFF;

    /**
     * Creates a session whose engine is attached later.
     *
     * @param device the captured device
     * @param plan the stream geometry
     */
    public RingCaptureSession(AudioDevice device, StreamPlan plan) {
        this.device = Objects.requireNonNull(device, "device");
        this.plan = Objects.requireNonNull(plan, "plan");
        this.layout = ChannelLayout.defaultFor(plan.channels());
        this.ring = new AudioRing(plan.channels(), plan.bufferFrames());
        this.buffer = new AudioBuffer(layout, plan.sampleRate(), plan.periodFrames());
        this.scratch = new float[plan.periodFrames() * plan.channels()];
        this.openNanos = System.nanoTime();
        this.latencyNanos = plan.latencyNanos();
    }

    /**
     * Attaches the engine that {@link #close()} stops; if the session was already closed, stops
     * it at once.
     *
     * @param grantedNanos the device buffer latency the operating system granted, in nanoseconds
     */
    public void attach(DeviceEngine engine, long grantedNanos) {
        this.latencyNanos = grantedNanos;
        this.engine = engine;
        if (closed.get()) {
            engine.stop();
        }
    }

    /**
     * Moves timestamp zero to another instant, so the timestamps share the clock of another stream, such
     * as the frames of the screen capture this session records the sound of; called before the session is
     * handed to its reader.
     *
     * @param originNanos the {@link System#nanoTime()} reading at which timestamp zero falls
     */
    public void alignTo(long originNanos) {
        this.aligned = true;
        this.openNanos = originNanos;
    }

    /**
     * Reports whether an echo canceller of the operating system processes the audio; called by the engine, before
     * the session is handed to its reader and whenever the state changes. A session the engine never tells is
     * {@link VoiceProcessingState#OFF}.
     *
     * @param state whether an echo canceller processes the audio
     */
    public void voiceProcessing(VoiceProcessingState state) {
        this.voiceProcessing = Objects.requireNonNull(state, "state");
    }

    /**
     * Returns the stream geometry.
     *
     * @return the plan
     */
    public StreamPlan plan() {
        return plan;
    }

    /**
     * Appends a packet captured by the device; called by the engine only.
     *
     * <p>A device may hand over, as its first packet, audio it captured before the session opened (a
     * Windows shared-mode capture delivers the engine period in progress when the stream started); timestamp
     * zero of a session that is not {@linkplain #alignTo(long) aligned} then moves back to the capture of
     * that first frame, so the timestamps of the first reads stay one period apart instead of clamping to
     * zero.
     *
     * @param samples the interleaved samples, in the session's format
     * @param frames the number of frames
     * @param captureNanos the {@link System#nanoTime()} at which the device captured the first
     * frame
     */
    public void deliver(float[] samples, int frames, long captureNanos) {
        if (frames <= 0) {
            return;
        }
        if (!delivered) {
            delivered = true;
            // moves timestamp zero back without a lock; an alignment meanwhile wins
            var open = openNanos;
            while (!aligned && captureNanos - open < 0 && !OPEN_NANOS.compareAndSet(this, open, captureNanos)) {
                open = openNanos;
            }
        }
        ring.append(samples, 0, frames, captureNanos);
    }

    /**
     * Reports that the device failed; the reader receives the queued audio, then the failure.
     *
     * @param exception the failure: a {@link CaptureException}, or the unchecked exception or error of a
     * defect
     */
    public void fail(Throwable exception) {
        ring.fail(exception);
    }

    /**
     * Reports that the device stopped delivering audio.
     */
    public void end() {
        ring.end();
    }

    /**
     * Returns whether the engine should stop: the session was closed or the device ended.
     *
     * @return whether the engine should stop
     */
    public boolean stopped() {
        return ring.stopped();
    }

    @Override
    public AudioDevice device() {
        return device;
    }

    @Override
    public int sampleRate() {
        return plan.sampleRate();
    }

    @Override
    public int channels() {
        return plan.channels();
    }

    @Override
    public ChannelLayout layout() {
        return layout;
    }

    @Override
    public int periodFrames() {
        return plan.periodFrames();
    }

    @Override
    public int bufferFrames() {
        return plan.bufferFrames();
    }

    @Override
    public long latencyMicros() {
        return latencyNanos / 1_000;
    }

    @Override
    public AudioBuffer read() throws CaptureException, InterruptedException {
        var count = readFrames(plan.periodFrames());
        if (count < 0) {
            return null;
        }
        var channels = plan.channels();
        var interleaved = scratch;
        for (var c = 0; c < channels; c++) {
            var plane = buffer.plane(c);
            for (var i = 0; i < count; i++) {
                plane[i] = interleaved[i * channels + c];
            }
        }
        buffer.setFrames(count);
        return buffer;
    }

    @Override
    public int read(float[] samples, int offset, int frames) throws CaptureException, InterruptedException {
        checkRange(samples.length, offset, frames);
        var count = readFrames(frames);
        if (count > 0) {
            System.arraycopy(scratch, 0, samples, offset, count * plan.channels());
        }
        return count;
    }

    @Override
    public int read(short[] samples, int offset, int frames) throws CaptureException, InterruptedException {
        checkRange(samples.length, offset, frames);
        var count = readFrames(frames);
        var interleaved = scratch;
        var total = Math.max(0, count) * plan.channels();
        for (var i = 0; i < total; i++) {
            samples[offset + i] = SampleCodec.toShort(interleaved[i]);
        }
        return count;
    }

    @Override
    public int available() {
        return ring.size();
    }

    @Override
    public long timestampMicros() {
        var captured = lastCaptureNanos;
        return captured == Long.MIN_VALUE ? 0 : Math.max(0, (captured - openNanos) / 1_000);
    }

    @Override
    public long delayMicros() {
        var captured = lastCaptureNanos;
        return captured == Long.MIN_VALUE ? 0 : Math.max(0, (System.nanoTime() - captured) / 1_000);
    }

    @Override
    public long overruns() {
        return ring.dropped();
    }

    @Override
    public VoiceProcessingState voiceProcessing() {
        return voiceProcessing;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ring.close();
        var current = engine;
        if (current != null) {
            current.stop();
        }
    }

    /**
     * Reads frames into the scratch array and updates the capture time.
     *
     * @param frames the number of frames
     * @return the frames read, or {@code -1} at the end
     * @throws CaptureException if the device fails
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    private int readFrames(int frames) throws CaptureException, InterruptedException {
        var needed = frames * plan.channels();
        if (scratch.length < needed) {
            scratch = new float[needed];
        }
        var count = ring.read(scratch, 0, frames);
        if (count > 0 && ring.anchor(anchor)) {
            lastCaptureNanos = anchor[1] + plan.nanos(ring.readStart() - anchor[0]);
        }
        return count;
    }

    /**
     * Checks that a run of frames fits in an array.
     *
     * @param length the array's length
     * @param offset the index of the first sample
     * @param frames the number of frames
     * @throws IndexOutOfBoundsException if the frames do not fit or {@code frames} is negative
     */
    private void checkRange(int length, int offset, int frames) {
        if (frames < 0) {
            throw new IndexOutOfBoundsException("negative frame count " + frames);
        }
        Objects.checkFromIndexSize(offset, (long) frames * plan.channels() > Integer.MAX_VALUE ? -1 : frames * plan.channels(), length);
    }
}

package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Holds one audio/video transcode that a thread runs and any thread may cancel.
 *
 * <p>{@link #run()} performs the transcode on the calling thread and returns when the output is
 * complete; a job with several outputs runs through {@link #runAll()}, which returns when every output is
 * complete. {@link #cancel()}, from any thread, makes a running {@link #run()} stop within a unit of the codecs'
 * work, such as a row of the picture being coded, and return {@link TranscodeOutcome.Canceled};
 * interrupting the running thread stops it at the same point, and ends a wait for a source or sink as well, with
 * {@link InterruptedException}. An interrupted run had no effect on a
 * {@linkplain com.github.auties00.smalt.io.MediaSink#isSeekable() seekable} sink, which is cut back to the position
 * it had when the run started; a sink that cannot seek keeps what it took. A canceled or failed run leaves the output
 * incomplete: what the sink holds is undefined, so the caller discards it. The job never closes a sink.
 *
 * <p>A job runs at most once. Its methods are thread-safe.
 */
public final class TranscodeJob {
    private final List<TranscodeInput> inputs;
    private final List<TranscodeOutput> outputs;

    /**
     * The cancellation shared with the run.
     */
    private final Cancellation cancellation;

    /**
     * Whether {@link #run()} was called.
     */
    private final AtomicBoolean ran;

    /**
     * Constructs a job.
     *
     * @param input   the input; not closed
     * @param output  the output, written from its position; not closed
     * @param options the job description
     */
    TranscodeJob(MediaSource input, MediaSink output, TranscodeOptions options) {
        this(List.of(TranscodeInput.of(Objects.requireNonNull(input, "input"))),
                List.of(new TranscodeOutput(output, options)));
    }

    /**
     * Constructs a job of several inputs or outputs.
     *
     * @param inputs the inputs, at least one
     * @param outputs the outputs, at least one
     * @throws NullPointerException if an element is {@code null}
     * @throws IllegalArgumentException if a list is empty
     */
    TranscodeJob(List<TranscodeInput> inputs, List<TranscodeOutput> outputs) {
        this.inputs = List.copyOf(inputs);
        this.outputs = List.copyOf(outputs);
        if (this.inputs.isEmpty() || this.outputs.isEmpty()) {
            throw new IllegalArgumentException("a transcode needs at least one input and one output");
        }
        this.cancellation = new Cancellation();
        this.ran = new AtomicBoolean();
    }

    /**
     * Returns the job description of the first output.
     *
     * @return the options
     */
    public TranscodeOptions options() {
        return outputs.getFirst().options();
    }

    /**
     * {@return the inputs, in the order the options' input indices count them}
     */
    public List<TranscodeInput> inputs() {
        return inputs;
    }

    /**
     * {@return the outputs, in the order {@link #runAll()} returns their results}
     */
    public List<TranscodeOutput> outputs() {
        return outputs;
    }

    /**
     * Runs the transcode on the calling thread.
     *
     * @return what was written, or {@link TranscodeOutcome.Canceled} if {@link #cancel()} was called before the
     * transcode completed
     * @throws IllegalArgumentException     if the options select a track the input lacks, or ask
     *                                      for a codec or a stream the container cannot carry
     * @throws IllegalStateException        if the job already ran, or has several outputs
     * @throws IOException            if reading the input or writing the output fails
     * @throws MediaException.Malformed     if the input is corrupt
     * @throws MediaException.Unsupported   if the input is not recognized, a stream must be copied
     *                                      but cannot be, or a needed decoder or encoder is
     *                                      missing (the exception names the artifact to add)
     * @throws MediaException.LimitExceeded if the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while the transcode runs
     */
    public TranscodeOutcome<TranscodeResult> run() throws IOException, MediaException, InterruptedException {
        if (outputs.size() > 1) {
            throw new IllegalStateException("the job has " + outputs.size() + " outputs: run it with runAll()");
        }
        return switch (runAll()) {
            case TranscodeOutcome.Completed<List<TranscodeResult>>(var results) ->
                    new TranscodeOutcome.Completed<>(results.getFirst());
            case TranscodeOutcome.Canceled<List<TranscodeResult>> _ -> new TranscodeOutcome.Canceled<>();
        };
    }

    /**
     * Runs the transcode of every output on the calling thread, reading the inputs once.
     *
     * @return what was written, one result per output in order, or {@link TranscodeOutcome.Canceled} if
     * {@link #cancel()} was called before the transcode completed
     * @throws IllegalArgumentException     if the options select a track or an input the job lacks, ask
     *                                      for a codec or a stream the container cannot carry, or the outputs
     *                                      differ in a setting of the input side
     * @throws IllegalStateException        if the job already ran
     * @throws IOException            if reading an input or writing an output fails
     * @throws MediaException.Malformed     if an input is corrupt
     * @throws MediaException.Unsupported   if an input is not recognized, a stream must be copied
     *                                      but cannot be, or a needed decoder or encoder is
     *                                      missing (the exception names the artifact to add)
     * @throws MediaException.LimitExceeded if an input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while the transcode runs
     */
    public TranscodeOutcome<List<TranscodeResult>> runAll() throws IOException, MediaException, InterruptedException {
        if (!ran.compareAndSet(false, true)) {
            throw new IllegalStateException("the job already ran");
        }
        try (var _ = cancellation.heed()) {
            return new TranscodeOutcome.Completed<>(new AvTranscode(inputs, outputs, cancellation).runAll());
        } catch (Cancellation.Canceled canceled) {
            return new TranscodeOutcome.Canceled<>();
        } catch (InterruptedException interrupted) {
            if (cancellation.delivered()) {
                return new TranscodeOutcome.Canceled<>();
            }
            throw interrupted;
        }
    }

    /**
     * Requests cancellation: a running {@link #run()} or {@link #runAll()} stops within a unit of the codecs' work,
     * and a later one stops before reading the input; either returns {@link TranscodeOutcome.Canceled}.
     *
     * <p>The request does not interrupt the running thread: a read or write that waits for a source or sink ends
     * first. To end such a wait too, interrupt the thread. A request that comes after the last unit of work leaves the
     * run complete.
     */
    public void cancel() {
        cancellation.cancel();
    }

    /**
     * Returns whether cancellation was requested.
     *
     * @return {@code true} once {@link #cancel()} ran
     */
    public boolean isCanceled() {
        return cancellation.isCanceled();
    }
}

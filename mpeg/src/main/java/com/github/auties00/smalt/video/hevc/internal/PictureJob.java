package com.github.auties00.smalt.video.hevc.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

/**
 * Decodes one picture whose slice segments have all been received, on the calling thread or on a
 * thread of the module's shared pool while the engine keeps parsing later pictures.
 *
 * <p>The engine parses the slice segment headers, manages the decoded picture buffer and appends
 * the slice segments of the picture with {@link #add(Slice)}; once the picture has received all of
 * them it runs the job, or starts it with {@link #start()}, and the job never waits for the
 * engine. Reference pictures are read only once their rows are published as final, so jobs of
 * consecutive pictures overlap safely (frame-level parallelism). A job only ever waits for jobs of
 * the same engine started before it, and the engine waits for its jobs in start order, so every
 * wait ends: see {@link ParallelBands#submit}.
 *
 * <p>A job is detached work ({@link ParallelBands#startDetached}): it belongs to the decoder, not to the call that
 * started it, and a helper decodes it whole. The thread that makes the decoder's calls may decode it too
 * ({@link #claim()}, {@link #decodeHere()}): it then decodes the slice segments in order and stops at the end of a
 * row of coding tree blocks when its call is interrupted; a started job is then handed back to the pool, which
 * continues from that row, and a job the engine runs itself (one thread) continues at its next
 * {@link #decodeHere()}. A call that waits for a job a helper decodes gives up the wait when it is interrupted
 * ({@link #awaitInterruptibly()}).
 */
final class PictureJob implements ParallelBands.Action<RuntimeException> {
    /**
     * One slice segment of the picture, owning a copy of its payload.
     *
     * @param header     the slice segment header
     * @param refList    the reference picture lists of the slice, or {@code null} for an intra
     *                   slice
     * @param sliceIndex the index of the slice in the picture's slice tables
     * @param data       the unescaped NAL unit payload, followed by {@link H264BitReader#PADDING}
     *                   zero bytes
     * @param size       the payload size
     * @param substreams the start of each wavefront substream in {@code data}, when the rows of the
     *                   slice segment may be decoded concurrently, or {@code null}
     */
    record Slice(HevcSliceHeader header, HevcFrame[][] refList, int sliceIndex, byte[] data, int size,
                 int[] substreams) {
    }

    /**
     * The derivation of an inter-layer reference picture the slices of the picture read, run
     * before them once the reference layer picture is decoded.
     *
     * @param reference the reference layer picture
     * @param target the inter-layer reference picture to fill
     * @param geometry the spatial relation of the layers
     * @param mapping the colour mapping table to apply, or {@code null}
     * @param samples whether inter-layer sample prediction is enabled
     * @param motion whether inter-layer motion prediction is enabled
     */
    record InterLayer(HevcFrame reference, HevcFrame target, InterLayerPicture.Geometry geometry,
                      HevcPps.ColourMapping mapping, boolean samples, boolean motion) {
    }

    /**
     * The inter-layer reference pictures to derive before the slices are decoded.
     */
    final List<InterLayer> interLayers = new ArrayList<>();

    /**
     * The idle working memories of the inter-layer derivations, shared by the jobs of one engine,
     * or {@code null} when the engine derives none.
     */
    Queue<InterLayerPicture.Scratch> scratches;

    /**
     * The picture being decoded.
     */
    final HevcFrame frame;

    /**
     * The coding information of the picture: one entry, or one per color plane with separate color
     * planes, indexed by {@code colour_plane_id}.
     */
    final PictureState[] states;

    /**
     * The sequence number of the job: its position in the decoding order of the engine.
     */
    final long sequence;

    /**
     * The slice segments of the picture, in decoding order.
     */
    final List<Slice> slices = new ArrayList<>();

    /**
     * The type of the decoded picture hash to check, as {@link HevcSei#hashType}, or -1.
     */
    int hashType = -1;

    /**
     * The decoded picture hash of each color component, valid when {@link #hashType} is not -1.
     */
    byte[][] hash;

    /**
     * The idle picture decoders shared by the jobs of one engine.
     */
    private final Queue<PictureDecoder> decoders;

    /**
     * Whether the work of the picture may run on several threads: the color planes of a picture
     * coded with separate color planes are then decoded concurrently.
     */
    final boolean parallel;

    /**
     * The handle of the started job, or {@code null} when it was not started on the pool; replaced when the job is
     * handed back to the pool part way.
     */
    private ParallelBands.Pending<Void, RuntimeException> pending;

    /**
     * The picture decoder of the picture while it is part decoded, or {@code null}.
     */
    private PictureDecoder decoder;

    /**
     * The first failure of the picture, read after {@link HevcFrame#awaitDone()}.
     */
    private volatile MediaException error;

    /**
     * Whether the job ended with an unchecked exception or an error, which {@link #join()} rethrows; written before
     * the picture is published as done.
     */
    private volatile boolean broken;

    /**
     * Constructs a job.
     *
     * @param frame    the picture to decode into
     * @param states   the coding information of the picture, one per color plane decoded apart
     * @param sequence the sequence number of the job
     * @param decoders the idle picture decoders
     * @param parallel whether the work of the picture may run on several threads
     */
    PictureJob(HevcFrame frame, PictureState[] states, long sequence, Queue<PictureDecoder> decoders,
               boolean parallel) {
        this.frame = frame;
        this.states = states;
        this.sequence = sequence;
        this.decoders = decoders;
        this.parallel = parallel;
    }

    /**
     * Takes an idle picture decoder, or creates one when none is idle.
     *
     * @return the decoder, to be handed back with {@link #release(PictureDecoder)}
     */
    PictureDecoder borrow() {
        var decoder = decoders.poll();
        return decoder != null ? decoder : new PictureDecoder();
    }

    /**
     * Hands back a picture decoder taken with {@link #borrow()}.
     *
     * @param decoder the decoder, which no longer decodes anything
     */
    void release(PictureDecoder decoder) {
        decoders.add(decoder);
    }

    /**
     * Appends a slice segment of the picture; only valid before the job runs.
     *
     * @param slice the slice segment
     */
    void add(Slice slice) {
        slices.add(slice);
    }

    /**
     * Starts decoding the picture on the shared pool.
     */
    void start() {
        pending = ParallelBands.startDetached(this);
    }

    /**
     * Returns whether a thread has started or finished decoding the picture.
     *
     * @return {@code true} once some thread claimed the job
     */
    boolean claimed() {
        return pending == null || pending.started();
    }

    /**
     * Waits until the picture is decoded, decoding it on the calling thread if no other thread has
     * started it; the engine calls it only once every job started before this one has finished or
     * been claimed. The wait is not interrupted: the picture is decoded whole.
     */
    void join() {
        if (!broken && frame.isDone()) {
            // done, possibly by the calling thread itself, with nothing to rethrow
            return;
        }
        if (pending != null) {
            pending.join();
        }
        frame.awaitDone();
    }

    /**
     * Prevents the job from running if no thread has started it, and otherwise waits until no thread runs it,
     * ignoring its failure.
     */
    void abandon() {
        if (pending != null) {
            pending.cancel();
        }
        frame.awaitDone();
    }

    /**
     * Waits until the picture is decoded as {@link #join()} does, except that the unchecked exception or error of a
     * job another thread started does not propagate from this call: {@link #join()} rethrows it later.
     */
    void await() {
        if (pending != null && pending.started()) {
            // a started computation is not canceled: this waits for it to end and ignores its failure
            pending.cancel();
            frame.awaitDone();
        } else {
            join();
        }
    }

    /**
     * Returns whether the job ended with an unchecked exception or an error; valid once the picture is done.
     *
     * @return {@code true} when {@link #join()} rethrows such a failure
     */
    boolean broken() {
        return broken;
    }

    /**
     * Prevents the job from running if no thread has started it.
     *
     * @return {@code true} if the job will never run, {@code false} if a thread started it
     */
    boolean cancel() {
        return pending == null || pending.tryCancel();
    }

    /**
     * Returns the first failure of the picture; valid once the picture is done.
     *
     * @return the failure, or {@code null}
     */
    MediaException error() {
        return error;
    }

    /**
     * Claims the job for the calling thread, the thread that makes the decoder's calls, if no helper started it.
     *
     * @return {@code true} if the caller now decodes the picture with {@link #decodeHere()}, {@code false} if a
     * helper decodes it or it is done
     */
    boolean claim() {
        return pending != null && !frame.isDone() && pending.tryCancel();
    }

    /**
     * Decodes the picture on the calling thread, which {@linkplain #claim() claimed} it or runs the engine's pictures
     * itself, answering an interrupt of its call between two slice segments and at the end of each row of coding
     * tree blocks. An unchecked exception or an error propagates and is not rethrown by {@link #join()}.
     *
     * @throws InterruptedException if the call was interrupted: the picture keeps its progress; a job started on
     * the pool is handed back to it, which continues it from the row where it stopped, and the engine's own job
     * continues at the next call of this method
     */
    void decodeHere() throws InterruptedException {
        var finished = false;
        try {
            decode(true);
            finished = true;
        } finally {
            if (!finished && pending != null && !frame.isDone()) {
                // paused: the pool continues the picture where it stopped
                pending = ParallelBands.startDetached(this);
            }
        }
    }

    /**
     * Waits until a helper has decoded the picture, giving up the wait when the call of the calling thread is
     * interrupted; the helper goes on.
     *
     * @throws InterruptedException if the call was interrupted
     */
    void awaitInterruptibly() throws InterruptedException {
        if (pending != null) {
            pending.awaitInterruptibly();
        }
    }

    /**
     * Returns whether the picture is decoded.
     *
     * @return {@code true} once the picture is published as done
     */
    boolean isDone() {
        return frame.isDone();
    }

    @Override
    public void run() {
        try {
            decode(false);
        } catch (InterruptedException impossible) {
            throw new AssertionError("a picture decoded whole was interrupted", impossible);
        }
    }

    /**
     * Decodes the picture, or what is left of it after a pause, and publishes it as done.
     *
     * @param stoppable whether the decoding answers an interrupt of the calling thread's call
     * @throws InterruptedException if {@code stoppable} and the call was interrupted: the job keeps its picture
     * decoder and its place in the picture
     */
    private void decode(boolean stoppable) throws InterruptedException {
        var decoder = this.decoder;
        var fresh = decoder == null;
        if (fresh) {
            decoder = borrow();
            this.decoder = decoder;
        }
        var completed = false;
        try {
            if (fresh) {
                deriveInterLayers();
            }
            error = decoder.decode(this, stoppable);
            completed = true;
        } catch (MediaException failure) {
            error = failure;
        } finally {
            if (!decoder.paused()) {
                if (!completed) {
                    frame.damaged = true;
                    // an unchecked exception or an error rather than a media failure: join() rethrows it when a
                    // helper ran the job, otherwise it propagated already
                    broken = error == null && !stoppable;
                }
                slices.clear();
                this.decoder = null;
                frame.publishDone();
                release(decoder);
            }
        }
    }

    /**
     * Derives the inter-layer reference pictures of the picture, each once its reference layer
     * picture is decoded; a job only waits for a job started before it.
     */
    private void deriveInterLayers() {
        if (interLayers.isEmpty()) {
            return;
        }
        var scratch = scratches.poll();
        if (scratch == null) {
            scratch = new InterLayerPicture.Scratch();
        }
        try {
            for (var task : interLayers) {
                task.reference().awaitDone();
                InterLayerPicture.derive(task.reference(), task.target(), task.geometry(), task.mapping(),
                        task.samples(), task.motion(), scratch);
            }
        } finally {
            scratches.add(scratch);
        }
    }
}

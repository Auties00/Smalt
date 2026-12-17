package com.github.auties00.smalt.internal.anim;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;

import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import java.io.IOException;
import java.util.Objects;

/**
 * Adds seeking to an animation reader that can be reopened from the start of its input.
 *
 * <p>A seek forwards composites the frames between the current position and the target; a seek
 * backwards reopens the animation and composites from its first frame. The frame displayed at the
 * target is composited during the seek and returned by the next {@link #read()}.
 *
 * <p>All that moves is the index of the next frame. The delegate is a cache of the canvas at one frame: an interrupted
 * call leaves it wherever it got to, the same call made again goes on from there, and any other call composites from
 * there, or from the start when the delegate is past the frame it needs.
 *
 * <p>An instance is not thread-safe.
 *
 * @implNote This implementation always composites from the first frame on a backward seek.
 * Starting from the closest earlier frame that covers the whole canvas without blending (a key
 * frame of the animation) would need an index of the frame headers, which the readers do not
 * keep.
 */
public final class SeekableAnimationReader implements AnimationReader {
    // TODO: start a backward seek at the closest earlier frame that does not depend on its predecessors

    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * Opens the animation from its start.
     */
    private final IoSupplier<AnimationReader, MediaException> opener;

    /**
     * The reader currently composited.
     */
    private AnimationReader delegate;

    /**
     * The index of the next frame {@link #delegate} composites.
     */
    private long reached;

    /**
     * The timestamp of the next frame {@link #delegate} composites.
     */
    private long start;

    /**
     * The last frame {@link #delegate} composited, when a seek found it and no {@link #read()} returned it yet, or
     * {@code null}.
     */
    private AnimationFrame found;

    /**
     * Whether {@link #delegate} failed at the frame {@link #reached}.
     */
    private boolean failed;

    /**
     * Whether {@link #delegate} has no more frames.
     */
    private boolean ended;

    /**
     * Constructs a reader.
     *
     * @param opener  reopens the animation from its start
     * @param initial the reader already opened by {@code opener}
     */
    private SeekableAnimationReader(IoSupplier<AnimationReader, MediaException> opener, AnimationReader initial) {
        this.opener = opener;
        this.delegate = initial;
    }

    /**
     * Opens an animation and makes it seekable.
     *
     * @param opener opens the animation from its start; called once now and again on every
     *               backward seek
     * @return the reader
     * @throws NullPointerException if {@code opener} is {@code null} or returns {@code null}
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static AnimationReader of(IoSupplier<AnimationReader, MediaException> opener) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(opener, "opener");
        return new SeekableAnimationReader(opener, Objects.requireNonNull(opener.get(), "reader"));
    }

    @Override
    public int width() {
        return delegate.width();
    }

    @Override
    public int height() {
        return delegate.height();
    }

    @Override
    public int loopCount() {
        return delegate.loopCount();
    }

    @Override
    public int frameCount() {
        return delegate.frameCount();
    }

    @Override
    public AnimationFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextFrame);
    }

    private AnimationFrame nextFrame() throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        if (state.ended) {
            return null;
        }
        if (found != null && reached == state.next + 1) {
            var frame = found;
            found = null;
            state.next = reached;
            return frame;
        }
        catchUp();
        try {
            return advance();
        } finally {
            follow();
        }
    }

    /**
     * Takes the delegate to the next frame of this reader, where an interrupted seek may have left it elsewhere.
     */
    private void catchUp() throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        if (reached > state.next) {
            reopen();
        }
        while (reached < state.next && advance() != null) {
            // composites the frames before it
        }
        if (state.failed && !failed) {
            try {
                advance();
            } catch (MediaException expected) {
                // the failure an earlier call has reported
            }
        }
    }

    private void reopen() throws IOException, MediaException, InterruptedException {
        var reopened = Objects.requireNonNull(opener.get(), "reader");
        delegate.close();
        delegate = reopened;
        reached = 0;
        start = 0;
        found = null;
        failed = false;
        ended = false;
    }

    /**
     * Composites the next frame of the delegate.
     *
     * @return the frame, or {@code null} at the end
     */
    private AnimationFrame advance() throws IOException, MediaException, InterruptedException {
        // the delegate may draw on the canvas of the frame even if it is interrupted
        found = null;
        AnimationFrame frame;
        try {
            frame = delegate.read();
        } catch (MediaException exception) {
            failed = true;
            throw exception;
        }
        if (frame == null) {
            ended = true;
        } else {
            reached++;
            start = frame.timestampMicros() + frame.durationMicros();
        }
        return frame;
    }

    /**
     * Makes the place of the delegate the place of this reader.
     */
    private void follow() {
        var state = calls.state();
        state.next = reached;
        state.failed = failed;
        state.ended = ended;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean isSeekable() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed     if a frame composited while seeking is corrupt
     * @throws MediaException.LimitExceeded if the frame count exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.run(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        if (state.failed) {
            // what follows a failure is up to the delegate
            catchUp();
        }
        if (micros < start || ended) {
            reopen();
        }
        AnimationFrame frame;
        try {
            do {
                frame = advance();
            } while (frame != null && start <= micros);
        } finally {
            follow();
        }
        if (frame != null) {
            found = frame;
            state.next = reached - 1;
        }
    }

    @Override
    public void close() {
        delegate.close();
    }

    /**
     * Where the reader is.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The index of the frame the next {@link #read()} returns.
         */
        private long next;

        /**
         * Whether compositing that frame failed.
         */
        private boolean failed;

        /**
         * Whether there is no such frame.
         */
        private boolean ended;

        @Override
        public void copyFrom(State from) {
            next = from.next;
            failed = from.failed;
            ended = from.ended;
        }
    }
}

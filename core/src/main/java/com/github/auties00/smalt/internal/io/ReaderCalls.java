package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Runs the calls of a reader so that an interrupted one has no effect: the state the reader had before the call is
 * saved first and put back when the call ends with {@link InterruptedException}, so that the same call can be made
 * again and any other call works as if the interrupted one had never been made.
 *
 * <p>A reader runs every method that reads its source or decodes through {@link #call} or {@link #run}, and the methods
 * that move it through {@link #seek}, which puts the state back on every failure. They check the interrupt status at
 * the start. A reader that drives others needs nothing more: during a {@code seek} every reader called inside it takes
 * part, so a seek over several of them moves all or none. A call inside another call of the same reader is part of the
 * outer one.
 *
 * <p>Instances are not thread-safe.
 *
 * @param <S> the type of the reader's state
 */
public final class ReaderCalls<S extends ReaderState<S>> {
    private static final ThreadLocal<Undo> UNDO = new ThreadLocal<>();

    private final Supplier<S> states;

    private final S state;

    private final S kept;

    private final SourceReader<?, ?> reader;

    private long keptPosition;

    private boolean running;

    private MediaSource releasedSource;

    private long releasedPosition;

    /**
     * Constructs the calls of a reader without a {@link SourceReader}.
     *
     * @param states creates a state, as a reader that was just opened has it
     */
    public ReaderCalls(Supplier<S> states) {
        this(states, null);
    }

    /**
     * Constructs the calls of a reader that reads its source in order through a {@link SourceReader}, whose position is
     * part of the state.
     *
     * @param states creates a state, as a reader that was just opened has it
     * @param reader the source reader, or {@code null} for none
     */
    public ReaderCalls(Supplier<S> states, SourceReader<?, ?> reader) {
        this.states = states;
        this.state = states.get();
        this.kept = states.get();
        this.reader = reader;
    }

    /**
     * Returns the state of the reader, always the same object.
     *
     * @return the state
     */
    public S state() {
        return state;
    }

    /**
     * Returns the source reader whose position is part of the state.
     *
     * @return the source reader, or {@code null} when the reader has none
     */
    public SourceReader<?, ?> reader() {
        return reader;
    }

    /**
     * Runs a call of the reader that returns a result.
     *
     * @param <T> the result type
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the reader does
     * @return the result of the call
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the thread is interrupted or the call throws it; the reader is then as it was
     */
    public <T, X extends Exception> T call(IoSupplier<T, X> call) throws IOException, X, InterruptedException {
        if (running) {
            return call.get();
        }
        begin();
        var interrupted = false;
        try {
            return call.get();
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            end(interrupted);
        }
    }

    /**
     * Runs a call of the reader that returns nothing.
     *
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the reader does
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the thread is interrupted or the call throws it; the reader is then as it was
     */
    public <X extends Exception> void run(Action<X> call) throws IOException, X, InterruptedException {
        call(() -> {
            call.run();
            return null;
        });
    }

    /**
     * Runs a call that moves the reader, and every reader it drives, or none of them: whatever the call throws, they
     * are as they were.
     *
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the reader does
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the thread is interrupted or the call throws it
     */
    public <X extends Exception> void seek(Action<X> call) throws IOException, X, InterruptedException {
        drive(call, true);
    }

    /**
     * Runs a call that moves the reader and the readers it drives, and that an interrupt takes back for all of them.
     * Any other failure leaves each of them where it is, unlike {@link #seek}.
     *
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the reader does
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the thread is interrupted or the call throws it; every reader is then as it was
     */
    public <X extends Exception> void seekUnlessInterrupted(Action<X> call) throws IOException, X,
            InterruptedException {
        drive(call, false);
    }

    private <X extends Exception> void drive(Action<X> call, boolean everyFailure) throws IOException, X,
            InterruptedException {
        if (running) {
            call.run();
            return;
        }
        begin();
        var outer = UNDO.get();
        var undo = new Undo();
        UNDO.set(undo);
        var undone = everyFailure;
        try {
            call.run();
            undone = false;
        } catch (InterruptedException exception) {
            undone = true;
            throw exception;
        } finally {
            if (outer == null) {
                UNDO.remove();
            } else {
                UNDO.set(outer);
            }
            if (undone) {
                undo.restore();
            } else if (outer != null) {
                outer.join(undo);
            } else {
                undo.release();
            }
            end(undone);
        }
    }

    /**
     * Runs a call that moves the reader without reading its source or waiting, and so cannot be interrupted. A seek of
     * another reader that this call is part of takes it back if it fails.
     *
     * @param <X> the checked exception of the call
     * @param call what the reader does
     * @throws X if the call throws it, having changed nothing
     */
    public <X extends Exception> void move(Move<X> call) throws X {
        var undo = running ? null : UNDO.get();
        if (undo != null) {
            undo.keep(this);
        }
        call.run();
    }

    /**
     * Runs calls of readers whose effect stays whatever becomes of the seek they are part of, such as reading packets
     * ahead into a queue that outlives the seek. Each of them is still taken back on its own when it is interrupted.
     *
     * <p>The seek must not have called these readers before, or it would take them back to that point without the
     * queue.
     *
     * @param <X> the checked exception of the call other than those of its source
     * @param call what the readers do
     * @throws IOException if the call throws it
     * @throws X if the call throws it
     * @throws InterruptedException if the call throws it
     */
    public static <X extends Exception> void apart(Action<X> call) throws IOException, X, InterruptedException {
        var undo = UNDO.get();
        if (undo == null) {
            call.run();
            return;
        }
        UNDO.remove();
        try {
            call.run();
        } finally {
            UNDO.set(undo);
        }
    }

    /**
     * Keeps what the running call did so far: an interrupt later in the call goes back to this point, and the call
     * made again goes on from it.
     *
     * <p>Only for work no caller can see, such as a packet of an inner reader that is held back until the call is made
     * again, or a part of an index: every other call must work as if this one had never been made. Outside a call
     * the method does nothing.
     */
    public void progress() {
        if (running) {
            save();
            release();
        }
    }

    /**
     * Tells a forward-only source that the bytes before a position are not read again, once the running call can no
     * longer be taken back: when it ends, or at the next {@link #progress()}. An interrupted call releases nothing.
     *
     * @param source the source, of any kind
     * @param position the position of the first byte still needed
     */
    public void release(MediaSource source, long position) {
        if (!ForwardOnlySource.isForwardOnly(source)) {
            return;
        }
        releasedSource = source;
        releasedPosition = position;
        if (!running) {
            release();
        }
    }

    private void begin() throws InterruptedException {
        ParallelBands.checkStop();
        save();
        var undo = UNDO.get();
        if (undo != null) {
            undo.keep(this);
        }
        running = true;
    }

    private void end(boolean undone) {
        running = false;
        if (undone) {
            restore(kept, keptPosition);
            releasedSource = null;
        } else {
            release();
        }
    }

    private void save() {
        kept.copyFrom(state);
        if (reader != null) {
            keptPosition = reader.position();
        }
    }

    private void restore(S from, long position) {
        state.copyFrom(from);
        state.restored();
        if (reader != null) {
            reader.seek(position);
        }
    }

    private void release() {
        var source = releasedSource;
        if (source == null) {
            return;
        }
        releasedSource = null;
        var undo = UNDO.get();
        if (undo != null) {
            undo.releases.add(new Release(source, releasedPosition));
        } else {
            ForwardOnlySource.release(source, releasedPosition);
        }
    }

    private Runnable snapshot() {
        var copy = states.get();
        copy.copyFrom(state);
        var position = reader != null ? reader.position() : 0;
        return () -> restore(copy, position);
    }

    /**
     * A call of a reader that returns nothing.
     *
     * @param <X> the checked exception of the call other than those of its source
     */
    @FunctionalInterface
    public interface Action<X extends Exception> {
        /**
         * Runs the call.
         *
         * @throws IOException if reading the source fails
         * @throws X if the call fails otherwise
         * @throws InterruptedException if the thread is interrupted
         */
        void run() throws IOException, X, InterruptedException;
    }

    /**
     * A call that moves a reader without reading.
     *
     * @param <X> the checked exception of the call
     */
    @FunctionalInterface
    public interface Move<X extends Exception> {
        /**
         * Runs the call.
         *
         * @throws X if the call fails
         */
        void run() throws X;
    }

    /**
     * The bytes a reader gave back while a seek that may still be taken back was running.
     */
    private record Release(MediaSource source, long position) {
    }

    /**
     * The readers a running seek called, each with the state it had when the seek first called it.
     */
    private static final class Undo {
        private final Map<ReaderCalls<?>, Runnable> kept = new IdentityHashMap<>();

        private final List<Release> releases = new ArrayList<>();

        private void keep(ReaderCalls<?> calls) {
            if (!kept.containsKey(calls)) {
                kept.put(calls, calls.snapshot());
            }
        }

        private void join(Undo inner) {
            inner.kept.forEach(kept::putIfAbsent);
            releases.addAll(inner.releases);
        }

        private void restore() {
            kept.values().forEach(Runnable::run);
        }

        private void release() {
            for (var release : releases) {
                ForwardOnlySource.release(release.source(), release.position());
            }
        }
    }
}

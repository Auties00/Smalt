package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The output of a writer whose calls have their whole effect or none when they are interrupted: a muxer writes its
 * {@link MediaSink} through this class.
 *
 * <p>A call is never taken back once it began, since a stream gives no bytes back and a copy of the writer's state per
 * packet would cost time. {@link #begin()} answers an interrupt before the call has changed anything. From then on
 * nothing waits without end: the writes go straight to the sink, and when one is interrupted, which by the contract of
 * {@link MediaSink} took nothing, that write and the later ones of the call are kept and owed to the sink. The call
 * completes and returns with the interrupt status set, and the next one hands over what is owed before it does
 * anything else. The methods a call uses in between declare no {@link InterruptedException}, so that the compiler
 * finds a call that could stop half way.
 *
 * <p>No later call could hand over what the last one owes. {@link #finish} therefore gathers what the writer's body
 * writes and hands it over at the end, the bytes past the end of the output first and the changes of earlier ones after
 * them. An interrupt before the first change takes the call back, with the writer's own undo; one that
 * comes later, when only small changes of a seekable sink are left, stays set while they complete. A long copy
 * ({@link #copy}) to a sink that cannot seek is the one thing that can be neither taken back nor completed: the call
 * then keeps its place, and only {@link #finish} made again, which goes on there, is accepted.
 *
 * <p>The same instance serves one writer and is not thread-safe.
 */
public final class CallOutput {
    /**
     * The longest {@link #copy} that {@link #finish} gathers in memory, so that it is written with the rest at once.
     */
    private static final int GATHERED_COPY = 8 << 20;

    private static final int CHUNK = 1 << 20;

    private static final int LARGEST_PART = Integer.MAX_VALUE - 8;

    private final MediaSink sink;

    private final boolean seekable;

    /**
     * What interrupted calls left to write, in order.
     */
    private final ArrayDeque<Part> owed;

    /**
     * The position of the writer, which is past that of the sink by what is owed or gathered.
     */
    private long position;

    /**
     * The position of the sink, or -1 when a failure left it unknown.
     */
    private long sinkPosition;

    private boolean started;

    private int depth;

    /**
     * Whether an interrupt of the running call was caught and is to be set again at its end.
     */
    private boolean interrupted;

    /**
     * What the body of {@link #finish} wrote, or {@code null} outside of it.
     */
    private List<Part> gathered;

    /**
     * What an interrupted {@link #finish} that cannot be taken back has not written yet, or {@code null}.
     */
    private ArrayDeque<Part> unfinished;

    /**
     * The position at which the last call began.
     */
    private long unfinishedFrom;

    /**
     * Whether the sink took bytes of the last call.
     */
    private boolean taken;
    /**
     * What the calls made since {@link #hold()} wrote, which {@link #finish} writes with its own, or {@code null}.
     */
    private List<Part> held;
    /**
     * The position of the writer when {@link #hold()} was called.
     */
    private long heldFrom;

    /**
     * Constructs the output of a writer. The sink is not called before {@link #start()} or {@link #begin()}.
     *
     * @param sink the sink the writer was given
     * @throws NullPointerException if {@code sink} is {@code null}
     */
    public CallOutput(MediaSink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.seekable = sink.isSeekable();
        this.owed = new ArrayDeque<>(0);
    }

    /**
     * Takes the sink's position as the writer's, once: the first {@link #begin()} does it for a writer that needs the
     * position no earlier.
     *
     * @return the position
     * @throws IOException if the position cannot be read
     */
    public long start() throws IOException {
        if (!started) {
            position = sink.position();
            sinkPosition = position;
            started = true;
        }
        return position;
    }

    /**
     * Returns whether bytes written earlier can be changed.
     *
     * @return whether the sink is seekable
     */
    public boolean isSeekable() {
        return seekable;
    }

    /**
     * Returns the position of the next write.
     *
     * @return the position in the sink
     */
    public long position() {
        return position;
    }

    /**
     * Moves the position of the next write. The sink follows at the next write or at the end of the call.
     *
     * @param position the position in the sink
     * @throws UnsupportedOperationException if the sink is not seekable and this is not its position
     */
    public void position(long position) {
        if (!seekable && position != this.position) {
            throw new UnsupportedOperationException("the sink is at offset " + this.position
                    + " and cannot move to offset " + position);
        }
        this.position = position;
    }

    /**
     * Starts a call other than the last one: answers an interrupt, and hands the sink what earlier calls owe it. Every
     * {@code begin()} that returns is followed by {@link #end()}, in a {@code finally} clause; a call inside another
     * call is part of it.
     *
     * @throws IllegalStateException if a {@link #finish} that cannot be taken back was interrupted
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted; the call has had no effect then
     */
    public void begin() throws IOException, InterruptedException {
        if (depth > 0) {
            depth++;
            return;
        }
        if (unfinished != null) {
            throw new IllegalStateException("finish() was interrupted after the sink, which cannot seek, took a part of"
                    + " it: only finish(), which goes on, or close() can follow");
        }
        ParallelBands.checkStop();
        start();
        settle();
        depth = 1;
    }

    /**
     * Ends a call: leaves the sink where the writer is, and sets the interrupt status if the call was interrupted.
     *
     * @throws IOException if moving the sink fails
     */
    public void end() throws IOException {
        if (--depth > 0) {
            return;
        }
        try {
            if (gathered == null && owed.isEmpty() && sinkPosition != position && sinkPosition >= 0) {
                move(position);
            }
        } catch (InterruptedException _) {
            // the next write moves it
            interrupted = true;
        } finally {
            var restored = interrupted;
            interrupted = false;
            Uninterruptible.restore(restored);
        }
    }

    /**
     * Writes bytes at the position.
     *
     * @param data the bytes
     * @throws IOException if writing the sink fails
     */
    public void write(byte[] data) throws IOException {
        write(data, 0, data.length);
    }

    /**
     * Writes bytes at the position.
     *
     * @param data the array of the bytes, which the caller may change afterwards
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @throws IOException if writing the sink fails
     */
    public void write(byte[] data, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, data.length);
        if (gathered != null) {
            gather(data, offset, length);
        } else {
            if (depth == 0) {
                throw new IllegalStateException("a write outside of a call");
            }
            if (!owed.isEmpty() || !put(position, data, offset, length)) {
                owed.add(new Bytes(position, Arrays.copyOfRange(data, offset, offset + length), length));
            }
        }
        position += length;
    }

    /**
     * Writes bytes that are read when they are written, such as those of a spool file, at the position. They must stay
     * readable until the output is finished.
     *
     * @param source the bytes
     * @param from the index of the first byte
     * @param length the number of bytes
     * @throws IOException if reading the bytes or writing the sink fails
     */
    public void copy(Stored source, long from, long length) throws IOException {
        if (gathered != null && length <= GATHERED_COPY) {
            var chunk = new byte[(int) Math.min(CHUNK, length)];
            var end = from + length;
            for (int count; from < end; from += count, position += count) {
                count = Copy.read(source, from, chunk, (int) Math.min(chunk.length, end - from));
                gather(chunk, 0, count);
            }
        } else {
            add(new Copy(position, source, from, length));
            position += length;
        }
    }

    /**
     * Makes a write that does not go to this output's sink, such as that of a segment of its own.
     *
     * @param step the write, made again as a whole if it is interrupted, possibly by a later call
     * @throws IOException if the write fails
     */
    public void step(Step step) throws IOException {
        add(new Outside(position, step));
    }

    private void add(Part part) throws IOException {
        if (gathered != null) {
            gathered.add(part);
            return;
        }
        if (owed.isEmpty()) {
            try {
                part.write(this);
                return;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        owed.add(part);
    }

    /**
     * Writes bytes to the sink.
     *
     * @return whether the sink took them: if not, the thread was interrupted
     */
    private boolean put(long position, byte[] data, int offset, int length) throws IOException {
        try {
            send(position, data, offset, length);
            return true;
        } catch (InterruptedException _) {
            interrupted = true;
            return false;
        }
    }

    private void send(long position, byte[] data, int offset, int length) throws IOException, InterruptedException {
        if (sinkPosition != position) {
            move(position);
        }
        // unknown if the sink fails
        sinkPosition = -1;
        try {
            sink.write(data, offset, length);
            sinkPosition = position + length;
            taken = true;
        } catch (InterruptedException exception) {
            sinkPosition = position;
            throw exception;
        }
    }

    private void move(long position) throws IOException, InterruptedException {
        sink.position(position);
        sinkPosition = position;
    }

    private void settle() throws IOException, InterruptedException {
        while (!owed.isEmpty()) {
            owed.getFirst().write(this);
            owed.removeFirst();
        }
        if (gathered == null && sinkPosition != position) {
            move(position);
        }
    }

    private void gather(byte[] data, int offset, int length) {
        for (var part : gathered.reversed()) {
            if (part instanceof Bytes bytes && bytes.take(position, data, offset, length)) {
                return;
            }
            if (position < part.end() && position + length > part.position()) {
                // replaces bytes of this part, so it must follow it
                break;
            }
        }
        gathered.add(new Bytes(position, Arrays.copyOfRange(data, offset, offset + length), length));
    }

    /**
     * Runs the last call of the writer, or goes on with one that was interrupted half way.
     *
     * <p>The body makes every check of the writer's state itself, since it does not run when the call goes on.
     *
     * @param <A> a checked exception of the body
     * @param <B> a checked exception of the body
     * @param <C> a checked exception of the body
     * @param body completes the output through the methods of this class
     * @param undo puts the writer back to its state at the time of this call; runs when the body fails, too
     * @throws IOException if the body throws it or writing the sink fails
     * @throws A if the body throws it
     * @throws B if the body throws it
     * @throws C if the body throws it
     * @throws InterruptedException if the thread is interrupted; the call has had no effect then, or goes on when it is
     * made again
     */
    public <A extends Exception, B extends Exception, C extends Exception> void finish(Body<A, B, C> body,
                                                                                      Runnable undo)
            throws IOException, A, B, C, InterruptedException {
        ParallelBands.checkStop();
        if (unfinished == null) {
            List<Part> parts;
            if (held != null) {
                parts = held;
                unfinishedFrom = heldFrom;
                held = null;
            } else {
                start();
                settle();
                parts = new ArrayList<>();
                gathered = parts;
                unfinishedFrom = position;
            }
            taken = false;
            var completed = false;
            try {
                body.run();
                completed = true;
            } finally {
                gathered = null;
                if (!completed) {
                    position = unfinishedFrom;
                    undo.run();
                }
            }
            unfinished = new ArrayDeque<>(parts.size());
            for (var part : parts) {
                if (part.position() >= unfinishedFrom) {
                    unfinished.add(part);
                }
            }
            for (var part : parts) {
                if (part.position() < unfinishedFrom) {
                    unfinished.add(part);
                }
            }
        }
        var keep = false;
        try {
            commit();
        } catch (InterruptedException exception) {
            // a part of it is in a sink that cannot give it back
            keep = taken && !seekable;
            if (!keep) {
                takeBack();
                undo.run();
                interrupted = false;
            }
            throw exception;
        } finally {
            if (!keep) {
                unfinished = null;
            }
            var restored = interrupted;
            interrupted = false;
            Uninterruptible.restore(restored);
        }
    }

    /**
     * Writes what the body of the last call gathered.
     *
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted before the first change of earlier bytes
     */
    private void commit() throws IOException, InterruptedException {
        while (!unfinished.isEmpty()) {
            var part = unfinished.getFirst();
            try {
                part.write(this);
            } catch (InterruptedException exception) {
                if (!taken || part.position() >= unfinishedFrom) {
                    throw exception;
                }
                interrupted = true;
                continue;
            }
            unfinished.removeFirst();
        }
        if (sinkPosition != position) {
            uninterruptibly(() -> move(position));
        }
    }

    /**
     * Leaves the sink as it was before the last call, which changed no earlier bytes.
     */
    private void takeBack() throws IOException {
        position = unfinishedFrom;
        if (taken) {
            uninterruptibly(() -> sink.truncate(position));
            sinkPosition = -1;
        }
        if (sinkPosition != position) {
            uninterruptibly(() -> move(position));
        }
    }

    /**
     * Records the position of the output between two calls of its writer, for a writer that another one drives and
     * takes back with its own call: running the result puts the output back. The sink must take back its bytes
     * itself, as one in memory that its owner cuts does.
     *
     * @return puts the output back to this time
     * @throws IllegalStateException if the output owes bytes or a call is running
     */
    public Runnable checkpoint() {
        if (!owed.isEmpty() || unfinished != null || depth > 0 || gathered != null) {
            throw new IllegalStateException("a checkpoint between the calls of an output that owes nothing");
        }
        var position = this.position;
        var sinkPosition = this.sinkPosition;
        var started = this.started;
        return () -> {
            this.position = position;
            this.sinkPosition = sinkPosition;
            this.started = started;
            owed.clear();
            unfinished = null;
            gathered = null;
            held = null;
            depth = 0;
        };
    }

    /**
     * Records the position of the output between two calls of its writer, as {@link #checkpoint()} does, and gathers
     * what the next calls write in memory instead of writing it, until {@link #finish} writes it with its own bytes in
     * one commit. A writer that drives this one through its last calls (a writer that encodes, whose flush makes the
     * last packets) can so take all of them back: nothing of them reached the sink before that commit, which keeps
     * the rules of {@link #finish}. Running the result puts the output back and ends the hold.
     *
     * <p>What earlier calls owe the sink is written first.
     *
     * @return puts the output back to this time and drops what the calls since wrote
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted; what is owed stays owed, and nothing is held
     * @throws IllegalStateException if a call is running
     */
    public Runnable hold() throws IOException, InterruptedException {
        if (depth == 0 && unfinished == null && gathered == null) {
            ParallelBands.checkStop();
            start();
            settle();
        }
        var restore = checkpoint();
        start();
        held = new ArrayList<>();
        heldFrom = position;
        gathered = held;
        return restore;
    }

    /**
     * {@return whether an interrupted {@link #finish} keeps its place: the sink, which cannot seek, took a part of
     * it, so only {@code finish}, which goes on, can follow}
     */
    public boolean finishing() {
        return unfinished != null;
    }

    /**
     * Forgets what is owed to the sink: the writer was closed.
     */
    public void close() {
        owed.clear();
        unfinished = null;
        gathered = null;
        held = null;
    }

    private void uninterruptibly(Step step) throws IOException {
        while (true) {
            try {
                step.run();
                return;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
    }

    /**
     * A write that does not go to the output's own sink.
     */
    @FunctionalInterface
    public interface Step {
        /**
         * Makes the write.
         *
         * @throws IOException if it fails
         * @throws InterruptedException if the thread is interrupted; the write is made again as a whole then
         */
        void run() throws IOException, InterruptedException;
    }

    /**
     * Bytes a writer keeps outside the heap until the output is written.
     */
    @FunctionalInterface
    public interface Stored {
        /**
         * Reads bytes.
         *
         * @param from the index of the first byte
         * @param target the array to fill from its start
         * @param length the most bytes to read, positive
         * @return the number of bytes read, positive
         * @throws IOException if the bytes cannot be read
         */
        int read(long from, byte[] target, int length) throws IOException;
    }

    /**
     * Completes the output of a writer.
     *
     * @param <A> a checked exception of the writer
     * @param <B> a checked exception of the writer
     * @param <C> a checked exception of the writer
     */
    @FunctionalInterface
    public interface Body<A extends Exception, B extends Exception, C extends Exception> {
        /**
         * Completes the output.
         *
         * @throws IOException if reading what the writer stored fails
         * @throws A if the writer fails
         * @throws B if the writer fails
         * @throws C if the writer fails
         */
        void run() throws IOException, A, B, C;
    }

    /**
     * A write that is made later.
     */
    private sealed interface Part {
        /**
         * Returns the position of the first byte in the sink.
         */
        long position();

        /**
         * Returns the position after the last byte in the sink.
         */
        long end();

        /**
         * Makes the write, or what is left of it.
         */
        void write(CallOutput output) throws IOException, InterruptedException;
    }

    /**
     * Bytes in memory.
     */
    private static final class Bytes implements Part {
        private final long position;

        private byte[] data;

        private int length;

        private Bytes(long position, byte[] data, int length) {
            this.position = position;
            this.data = data;
            this.length = length;
        }

        /**
         * Replaces or appends bytes.
         *
         * @return whether the bytes belong to this part, which holds them now
         */
        private boolean take(long at, byte[] bytes, int offset, int count) {
            var start = at - position;
            if (start < 0 || start > length || start < length && start + count > length
                    || start + count > LARGEST_PART) {
                return false;
            }
            var end = (int) start + count;
            if (end > data.length) {
                data = Arrays.copyOf(data, (int) Math.clamp(2L * data.length, end, LARGEST_PART));
            }
            System.arraycopy(bytes, offset, data, (int) start, count);
            length = Math.max(length, end);
            return true;
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public long end() {
            return position + length;
        }

        @Override
        public void write(CallOutput output) throws IOException, InterruptedException {
            output.send(position, data, 0, length);
        }
    }

    /**
     * Stored bytes, written in chunks: an interrupt leaves the chunks not yet written.
     */
    private static final class Copy implements Part {
        private final long position;

        private final Stored source;

        private final long from;

        private final long length;

        private long written;

        private Copy(long position, Stored source, long from, long length) {
            this.position = position;
            this.source = source;
            this.from = from;
            this.length = length;
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public long end() {
            return position + length;
        }

        @Override
        public void write(CallOutput output) throws IOException, InterruptedException {
            var chunk = new byte[(int) Math.min(CHUNK, length - written)];
            while (written < length) {
                var count = read(source, from + written, chunk, (int) Math.min(chunk.length, length - written));
                output.send(position + written, chunk, 0, count);
                written += count;
            }
        }

        private static int read(Stored source, long from, byte[] target, int length) throws IOException {
            var count = source.read(from, target, length);
            if (count <= 0) {
                throw new EOFException("the stored data ends at " + from);
            }
            return count;
        }
    }

    /**
     * A write outside the sink.
     */
    private record Outside(long position, Step step) implements Part {
        @Override
        public long end() {
            return position;
        }

        @Override
        public void write(CallOutput output) throws IOException, InterruptedException {
            step.run();
        }
    }
}

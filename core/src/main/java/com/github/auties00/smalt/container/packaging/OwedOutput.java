package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The files of a presentation, with the operations on them that a call still owes.
 *
 * <p>A call of the presentation runs its body {@linkplain #defer() deferring}: the first file operation an interrupt
 * ends took nothing (the contracts of {@link MediaSink} and {@link PackageOutput}), so it and every later one of the
 * call are recorded, in order, instead of made, and the call goes on to its end and returns with the interrupt status
 * set. The presentation, its muxers and its streams are then in the state of a call that completed, and only the files
 * lag behind by the recorded operations: the next call {@linkplain #settle() makes them} first, and an interrupt there
 * ends that call before it had any effect. So no state is saved per packet, and the files end up as those of a run that
 * was never interrupted.
 *
 * <p>Outside a deferring body (while the presentation is planned) an interrupt ends the operation with
 * {@link InterruptedException}, as the wrapped output does. {@link #gather()} records every operation of a body, for a
 * call that decides whether its operations happen only once it knows them all.
 *
 * <p>A file whose opening is owed tells its position from the operations recorded on it and says it cannot seek: the
 * streams then gather what they write into it, which gives the same bytes as writing in place.
 */
final class OwedOutput implements PackageOutput {
    /**
     * The output the operations are made on.
     */
    private final PackageOutput output;

    /**
     * The operations owed, in order.
     */
    private final ArrayDeque<Operation> owed = new ArrayDeque<>();

    /**
     * Whether an interrupted operation is owed instead of thrown.
     */
    private boolean deferring;

    /**
     * Whether every operation is owed.
     */
    private boolean gathering;

    /**
     * Whether an operation of the running body was interrupted.
     */
    private boolean interrupted;

    /**
     * The files open, as the operations made and owed leave them.
     */
    private final List<File> open = new ArrayList<>();

    /**
     * The number of operations the last {@link #settle()} made.
     */
    private int settled;

    /**
     * Wraps an output.
     *
     * @param output the output the operations are made on
     */
    OwedOutput(PackageOutput output) {
        this.output = Objects.requireNonNull(output, "output");
    }

    /**
     * Makes the operations owed, in order, after checking the thread's interrupt status.
     *
     * @throws IOException if an operation fails
     * @throws InterruptedException if the thread is interrupted before or while an operation waits; the operations
     * not made stay owed
     */
    void settle() throws IOException, InterruptedException {
        settled = 0;
        ParallelBands.checkStop();
        while (!owed.isEmpty()) {
            // an operation that took its bytes may return with the status set: the next one is not begun
            ParallelBands.checkStop();
            owed.peekFirst().run(output);
            owed.pollFirst();
            settled++;
        }
    }

    /**
     * {@return the number of operations the last {@link #settle()} made, before it returned or was interrupted}
     */
    int settled() {
        return settled;
    }

    /**
     * Records the state of the files between two calls, when nothing is owed, for a call whose operations are all
     * gathered and that may be taken back before any is made.
     *
     * @return drops the operations owed since and puts the files back: their positions, whether they are closed; the
     * files opened since are forgotten
     * @throws IllegalStateException if operations are owed or a body is running
     */
    Runnable checkpoint() {
        if (!owed.isEmpty() || deferring) {
            throw new IllegalStateException("a checkpoint between the calls of an output that owes nothing");
        }
        var files = List.copyOf(open);
        var positions = new long[files.size()];
        for (var index = 0; index < positions.length; index++) {
            positions[index] = files.get(index).position;
        }
        return () -> {
            owed.clear();
            deferring = false;
            gathering = false;
            interrupted = false;
            open.clear();
            open.addAll(files);
            for (var index = 0; index < positions.length; index++) {
                var file = files.get(index);
                file.position = positions[index];
                file.closed = false;
            }
        };
    }

    /**
     * {@return whether operations are owed}
     */
    boolean owes() {
        return !owed.isEmpty();
    }

    /**
     * Begins a body whose interrupted operations are owed.
     */
    void defer() {
        deferring = true;
        interrupted = false;
    }

    /**
     * Begins a body whose operations are all owed, made by {@link #settle()} at its end.
     */
    void gather() {
        defer();
        gathering = true;
    }

    /**
     * Ends the body begun by {@link #defer()} or {@link #gather()}, setting the interrupt status again when an
     * operation of it was interrupted.
     */
    void end() {
        deferring = false;
        gathering = false;
        var restored = interrupted;
        interrupted = false;
        Uninterruptible.restore(restored);
    }

    /**
     * Forgets the owed operations, closing the files whose closing was owed: the presentation is closed.
     */
    void abandon() {
        for (var operation : owed) {
            if (operation instanceof Close(var file) && file.target != null) {
                try {
                    file.target.close();
                } catch (IOException _) {
                    // closing after a failure must not hide it
                }
            }
        }
        owed.clear();
    }

    @Override
    public MediaSink open(String name) throws IOException, InterruptedException {
        Objects.requireNonNull(name, "name");
        if (!owing()) {
            try {
                var target = output.open(name);
                var file = new File(target, target.isSeekable(), target.position());
                open.add(file);
                return file;
            } catch (InterruptedException interrupt) {
                interrupted(interrupt);
            }
        }
        var file = new File(null, false, 0);
        owed.addLast(new Open(file, name));
        open.add(file);
        return file;
    }

    @Override
    public void delete(String name) throws IOException, InterruptedException {
        Objects.requireNonNull(name, "name");
        if (!owing()) {
            try {
                output.delete(name);
                return;
            } catch (InterruptedException interrupt) {
                interrupted(interrupt);
            }
        }
        owed.addLast(new Delete(name));
    }

    /**
     * {@return whether the next operation is owed: in a body that gathers, after an operation was owed, or once the
     * thread is interrupted, which an operation that took its bytes may leave set}
     */
    private boolean owing() {
        return gathering || !owed.isEmpty() || deferring && Thread.currentThread().isInterrupted();
    }

    /**
     * Answers an interrupted operation, which took nothing: outside a body it is thrown, inside it is owed.
     *
     * @param interrupt the interrupt
     * @throws InterruptedException outside a deferring body
     */
    private void interrupted(InterruptedException interrupt) throws InterruptedException {
        if (!deferring) {
            throw interrupt;
        }
        interrupted = true;
    }

    /**
     * An operation on the output.
     */
    private sealed interface Operation {
        /**
         * Makes the operation, which takes nothing when it is interrupted.
         *
         * @param output the output of the files
         * @throws IOException if it fails
         * @throws InterruptedException if the thread is interrupted while it waits
         */
        void run(PackageOutput output) throws IOException, InterruptedException;
    }

    /**
     * Opens a file.
     *
     * @param file the file
     * @param name its name
     */
    private record Open(File file, String name) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException, InterruptedException {
            file.target = output.open(name);
        }
    }

    /**
     * Deletes a file.
     *
     * @param name its name
     */
    private record Delete(String name) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException, InterruptedException {
            output.delete(name);
        }
    }

    /**
     * Writes bytes into a file.
     *
     * @param file the file
     * @param bytes the bytes
     */
    private record Write(File file, byte[] bytes) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException, InterruptedException {
            file.target.write(ByteBuffer.wrap(bytes));
        }
    }

    /**
     * Moves in a file.
     *
     * @param file the file
     * @param position the new position
     */
    private record Seek(File file, long position) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException, InterruptedException {
            file.target.position(position);
        }
    }

    /**
     * Cuts a file.
     *
     * @param file the file
     * @param size the new size
     */
    private record Truncate(File file, long size) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException, InterruptedException {
            file.target.truncate(size);
        }
    }

    /**
     * Finishes a file.
     *
     * @param file the file
     */
    private record Finish(File file) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException, InterruptedException {
            file.target.finish();
        }
    }

    /**
     * Closes a file.
     *
     * @param file the file
     */
    private record Close(File file) implements Operation {
        @Override
        public void run(PackageOutput output) throws IOException {
            file.target.close();
        }
    }

    /**
     * A file of the output, whose operations are made at once or owed.
     */
    private final class File implements MediaSink {
        /**
         * The sink of the file, or {@code null} while its opening is owed.
         */
        private MediaSink target;

        /**
         * Whether the file can seek, fixed when it is opened.
         */
        private final boolean seekable;

        /**
         * The position after the operations made and owed.
         */
        private long position;

        /**
         * Whether the file is closed.
         */
        private boolean closed;

        /**
         * Creates a file.
         *
         * @param target the sink, or {@code null} while its opening is owed
         * @param seekable whether the file can seek
         * @param position its position
         */
        private File(MediaSink target, boolean seekable, long position) {
            this.target = target;
            this.seekable = seekable;
            this.position = position;
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public void position(long position) throws IOException, InterruptedException {
            if (position < 0) {
                throw new IllegalArgumentException("negative position: " + position);
            }
            if (!seekable && position != this.position) {
                throw new UnsupportedOperationException("the file cannot seek");
            }
            if (!owing()) {
                try {
                    target.position(position);
                    this.position = position;
                    return;
                } catch (InterruptedException interrupt) {
                    interrupted(interrupt);
                }
            }
            owed.addLast(new Seek(this, position));
            this.position = position;
        }

        @Override
        public boolean isSeekable() {
            return seekable;
        }

        @Override
        public void write(ByteBuffer data) throws IOException, InterruptedException {
            var length = data.remaining();
            if (!owing()) {
                try {
                    target.write(data);
                    position += length;
                    return;
                } catch (InterruptedException interrupt) {
                    interrupted(interrupt);
                }
            }
            var bytes = new byte[length];
            data.get(bytes);
            owed.addLast(new Write(this, bytes));
            position += length;
        }

        @Override
        public void truncate(long size) throws IOException, InterruptedException {
            if (!owing()) {
                try {
                    target.truncate(size);
                    position = target.position();
                    return;
                } catch (InterruptedException interrupt) {
                    interrupted(interrupt);
                }
            }
            owed.addLast(new Truncate(this, size));
            position = Math.min(position, size);
        }

        @Override
        public void finish() throws IOException, InterruptedException {
            if (!owing()) {
                try {
                    target.finish();
                    return;
                } catch (InterruptedException interrupt) {
                    interrupted(interrupt);
                }
            }
            owed.addLast(new Finish(this));
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            open.remove(this);
            if (owing()) {
                owed.addLast(new Close(this));
            } else {
                target.close();
            }
        }
    }
}

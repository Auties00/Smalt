package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Random;

/**
 * A sink whose chosen calls are interrupted as the contract of {@link MediaSink} allows: the call throws and the sink took
 * nothing, or the sink took everything and returns with the interrupt status set.
 */
public final class InterruptedSink implements MediaSink {
    /**
     * What an interrupt does to a call.
     */
    public enum Moment {
        /**
         * The call throws {@link InterruptedException} before it took anything.
         */
        BEFORE,
        /**
         * The call takes everything and returns with the interrupt status set.
         */
        AFTER
    }

    private final MediaSink target;

    private final boolean seekable;

    private int calls;

    private int first = Integer.MAX_VALUE;

    private int count;

    private int every;

    private final Random random = new Random(7);

    private Moment moment = Moment.BEFORE;

    /**
     * Constructs a sink that is not interrupted before one of the arming methods is called.
     *
     * @param target the sink written
     * @param seekable whether this sink is seekable
     */
    public InterruptedSink(MediaSink target, boolean seekable) {
        this.target = target;
        this.seekable = seekable;
    }

    /**
     * Interrupts some calls in a row.
     *
     * @param first the number of the first one, counted from 1 over the life of the sink
     * @param count how many calls from it on are interrupted, the repeated ones included
     * @param moment what the interrupt does to them
     */
    public void arm(int first, int count, Moment moment) {
        this.first = first;
        this.count = count;
        this.moment = moment;
    }

    /**
     * Refuses most calls, at random moments that are the same in every run.
     *
     * @param every how many calls are made for one that passes, on average, at least 2
     */
    public void armEvery(int every) {
        this.every = every;
    }

    /**
     * Returns the number of calls made, the interrupted ones included.
     *
     * @return the number of {@code write}, {@code position(long)}, {@code truncate} and {@code finish} calls
     */
    public int calls() {
        return calls;
    }

    @Override
    public long position() throws IOException {
        return target.position();
    }

    @Override
    public void position(long position) throws IOException, InterruptedException {
        if (!seekable && position != target.position()) {
            throw new UnsupportedOperationException("not seekable");
        }
        call(() -> target.position(position));
    }

    @Override
    public boolean isSeekable() {
        return seekable;
    }

    @Override
    public void write(ByteBuffer data) throws IOException, InterruptedException {
        call(() -> target.write(data));
    }

    @Override
    public void truncate(long size) throws IOException, InterruptedException {
        call(() -> target.truncate(size));
    }

    @Override
    public void finish() throws IOException, InterruptedException {
        call(target::finish);
    }

    @Override
    public void close() throws IOException {
        target.close();
    }

    private void call(Call call) throws IOException, InterruptedException {
        var number = ++calls;
        var interrupted = every > 0 ? random.nextInt(every) != 0 : number >= first && number - first < count;
        if (interrupted && moment == Moment.BEFORE) {
            throw new InterruptedException("call " + number + " of the sink");
        }
        call.run();
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private interface Call {
        void run() throws IOException, InterruptedException;
    }
}

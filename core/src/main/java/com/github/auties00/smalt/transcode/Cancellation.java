package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.task.Uninterruptible;

/**
 * Carries the cancellation request of one transcode between the thread that runs it and the
 * threads that may cancel it.
 *
 * <p>The request is a {@link ParallelBands.StopSignal}, so a codec that computes stops at its next unit of work, as it
 * does for an interrupt; the run itself checks the request between packets and frames. A read or write of the job's
 * sources and sinks goes through {@link JobIo}, which brackets it with {@link #enterIo()} and {@link #leaveIo()}: a
 * request that comes before the call ends it before it waits, and one that comes while it waits interrupts the
 * running thread, once, so that a wait of the source or sink that no signal reaches ends too.
 *
 * <p>The interrupt is the only one this class makes, and it never outlives the call it was made for: {@link #leaveIo()}
 * takes it back before the call returns, and the run, which tells it from an interrupt of another caller by when it
 * arrived, reports the request as {@link TranscodeOutcome.Canceled}. An interrupt of another caller that the run saw
 * first stays reported: {@link #end(boolean)} sets the interrupt status again. Two interrupts that reach the thread
 * before it wakes from the wait are one, as they are for the JDK; the run counts them as the request.
 *
 * <p>An instance is thread-safe.
 */
final class Cancellation {
    /**
     * Signals that cancellation was requested; one preallocated instance, without a stack trace, caught by
     * {@link TranscodeJob#runAll()}, which reports {@link TranscodeOutcome.Canceled}.
     */
    static final class Canceled extends Exception {
        /**
         * The only instance.
         */
        static final Canceled INSTANCE = new Canceled();

        /**
         * Constructs the instance.
         */
        private Canceled() {
            super("the transcode was canceled", null, false, false);
        }
    }

    /**
     * The request.
     */
    private final ParallelBands.StopSignal signal = new ParallelBands.StopSignal();

    /**
     * Guards {@link #runner}, {@link #waiting}, {@link #posted} and {@link #pending}, and makes the interrupt of
     * {@link #cancel()} and the end of the wait it is for exclude each other.
     */
    private final Object lock = new Object();

    /**
     * The thread that runs the job, between {@link #start()} and {@link #end(boolean)}, or {@code null}.
     */
    private Thread runner;

    /**
     * Whether the runner waits for a source or sink that the request ends with an interrupt.
     */
    private boolean waiting;

    /**
     * Whether {@link #cancel()} interrupted the runner; it does so once.
     */
    private boolean posted;

    /**
     * Whether the interrupt of {@link #cancel()} was made and {@link #leaveIo()} did not take it back yet.
     */
    private boolean pending;

    /**
     * Constructs an instance that is not canceled.
     */
    Cancellation() {
    }

    /**
     * Requests cancellation, and interrupts the running thread if it waits for a source or sink of the job.
     *
     * <p>The interrupt is made once, never on the calling thread, which is not waiting, and never on a thread that
     * left the wait: the end of the wait takes the lock this holds while it interrupts.
     */
    void cancel() {
        signal.request();
        synchronized (lock) {
            if (waiting && !posted && runner != Thread.currentThread()) {
                posted = true;
                pending = true;
                runner.interrupt();
            }
        }
    }

    /**
     * Returns whether cancellation was requested.
     *
     * @return {@code true} once {@link #cancel()} ran
     */
    boolean isCanceled() {
        return signal.requested();
    }

    /**
     * Makes the codec calls of the calling thread answer the request, until the returned scope is closed.
     *
     * @return the scope to close when the run ends
     */
    ParallelBands.SignalScope heed() {
        return ParallelBands.heed(signal);
    }

    /**
     * Starts the run on the calling thread: from now until {@link #end(boolean)}, a request interrupts it while it
     * waits for a source or sink.
     */
    void start() {
        synchronized (lock) {
            runner = Thread.currentThread();
        }
    }

    /**
     * Ends the waits a request interrupts: later reads and writes of the job's sources and sinks pass through, which
     * the cleanup of an interrupted run needs, since it repeats a write that an interrupt ends.
     */
    void stopWatching() {
        synchronized (lock) {
            runner = null;
        }
    }

    /**
     * Ends the run on the calling thread, after which a request interrupts nothing, and settles its interrupt status:
     * an interrupt of another caller that ended the run is set again, and once the request reached the run, the
     * status the request left behind (a part of the run that cannot stop keeps an interrupt for later, and so sets it
     * again) is cleared.
     *
     * @param foreign whether the run ended with an {@link InterruptedException} that the request did not cause
     */
    void end(boolean foreign) {
        stopWatching();
        if (foreign) {
            Uninterruptible.restore(true);
        } else if (signal.requested() && signal.delivered()) {
            Thread.interrupted();
        }
    }

    /**
     * Starts a read or write of a source or sink of the job.
     *
     * <p>On the running thread, inside the scope of {@link #heed()} and outside a part of the run that no interrupt
     * ends, a request that came before ends the call here, which counts as its delivery; a request that comes later
     * interrupts the wait. Elsewhere this does nothing.
     *
     * @return whether the call is watched, so that {@link #leaveIo()} must follow it
     * @throws InterruptedException if cancellation was requested; the call must not start
     */
    boolean enterIo() throws InterruptedException {
        if (Thread.currentThread() != runner || !ParallelBands.heeds(signal)) {
            return false;
        }
        synchronized (lock) {
            waiting = true;
        }
        // an interrupt of another caller goes first: the wait reports it
        if (!Thread.currentThread().isInterrupted() && ParallelBands.deliver(signal)) {
            leaveIo();
            throw new InterruptedException("the transcode was canceled");
        }
        return true;
    }

    /**
     * Ends a watched read or write, and takes back the interrupt {@link #cancel()} made during it, so that it never
     * outlives the call.
     *
     * @return {@link IoEnd#NONE} if no interrupt was made during the call; {@link IoEnd#LANDED} if one was and the
     * interrupt status was still set (a wait that ended with {@link InterruptedException} ended before it, for another
     * reason); {@link IoEnd#TAKEN} if the call consumed it
     */
    IoEnd leaveIo() {
        synchronized (lock) {
            waiting = false;
            if (!pending) {
                return IoEnd.NONE;
            }
            pending = false;
        }
        return Thread.interrupted() ? IoEnd.LANDED : IoEnd.TAKEN;
    }

    /**
     * Records that a read or write that the interrupt of {@link #cancel()} ended stands for the request, so that the
     * {@link InterruptedException} it ends with reports {@link TranscodeOutcome.Canceled}.
     */
    void deliver() {
        ParallelBands.deliver(signal);
    }

    /**
     * How a watched read or write ended with respect to the interrupt of {@link #cancel()}.
     */
    enum IoEnd {
        /**
         * No interrupt was made during the call.
         */
        NONE,

        /**
         * The interrupt arrived after the call stopped waiting: the call's outcome is its own.
         */
        LANDED,

        /**
         * The call consumed the interrupt: it ended because of the request.
         */
        TAKEN
    }

    /**
     * Returns whether an {@link InterruptedException} that ended the run stands for the request rather than for an
     * interrupt of the running thread. Called by the running thread.
     *
     * @return {@code true} if a codec call saw the request
     */
    boolean delivered() {
        return signal.delivered();
    }

    /**
     * Stops the transcode when cancellation was requested or the running thread was interrupted.
     *
     * <p>An interrupt is reported as {@link InterruptedException}, which clears the interrupt status as a thrown
     * {@link InterruptedException} does.
     *
     * @throws Canceled if cancellation was requested
     * @throws InterruptedException if the running thread was interrupted
     */
    void check() throws Canceled, InterruptedException {
        if (signal.requested()) {
            throw Canceled.INSTANCE;
        }
        if (Thread.interrupted()) {
            throw new InterruptedException("the transcode thread was interrupted");
        }
    }
}

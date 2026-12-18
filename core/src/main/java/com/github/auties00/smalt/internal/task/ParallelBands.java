package com.github.auties00.smalt.internal.task;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs the parallel work of every codec and picture operation of the module on one shared,
 * bounded set of helper threads.
 *
 * <p>This class is internal to the module. It offers four shapes of work:
 * <ul>
 *   <li>{@link #run(int, Band)} computes the independent bands of an operation, typically rows of
 *       a picture, and returns when every band has completed;</li>
 *   <li>{@link #invokeAll(List)} runs independent computations and returns their results in
 *       submission order;</li>
 *   <li>{@link #pipeline(int, Band)} runs the stages of a pipeline, each of which may wait for
 *       the progress of the stages before it;</li>
 *   <li>{@link #submit(Task)} and {@link #start(Action)} start one computation that overlaps
 *       with the caller's own work, which later waits for it with {@link Pending#join()}.</li>
 * </ul>
 *
 * <p>The calling thread always takes part: it claims the tasks of its own batch together with the
 * helpers it wakes, and runs a started computation itself when it waits for one no helper has
 * picked up. Progress therefore never depends on a helper being free, whatever other operations
 * occupy the helpers, and a task may itself fan out (the thread running it takes part in the
 * nested batch the same way) without any risk of deadlock. Bands and the computations of
 * {@link #invokeAll} must not wait for one another; pipeline stages may wait for earlier stages,
 * and a started computation for the computations its thread started before it (see
 * {@link #submit(Task)}). Every result is computed from its own inputs, so the outcome is the
 * same whatever the scheduling.
 *
 * <p>Codecs and picture operations wrap each public call in an {@link #operation()}, and a decoder,
 * reader or encoder that is called over and over wraps its calls in an {@link Operation} of its
 * own. Operations decide how long a calling virtual thread keeps its carrier (see
 * {@link #checkpoint()}) and how many threads {@link #available()} reports.
 *
 * <p>Failures never interrupt a batch: every task runs to completion, then the failure of the
 * first failing task in index order is rethrown unchanged on the calling thread, whatever its type,
 * with the distinct failures of the later tasks added to it, in index order, as suppressed exceptions.
 * The checked exceptions a task may throw are a type parameter of its functional interface
 * ({@link Band}, {@link InputBand}, {@link Task}, {@link Action}, {@link InputAction}), and the method that
 * runs it declares the same, so a checked failure crosses threads as itself and is never wrapped.
 * Every wait of this class is uninterruptible: it is part of a bounded computation, so it returns
 * normally with the interrupt status of the thread still set.
 *
 * <p>The interruptible forms ({@link #runInterruptibly}, {@link #pipelineInterruptibly},
 * {@link #invokeAllInterruptibly}, {@link #submitInterruptibly}, {@link #startInterruptibly},
 * {@link #runInput} and {@link #startInput}) run work that stops when the call that posted it is
 * interrupted. Each posts its work with a stop request of its own, nested in the stop request of the
 * work the posting thread runs, if any. Their tasks call {@link #checkStop()} at the boundaries of
 * their units of work (rows, tiles, bands, pictures): on the thread that made the call, it reads and
 * clears the interrupt status and, when it was set, requests the stop of the outermost work of the
 * call; on every thread it throws {@link InterruptedException} once a stop of the work it runs, or of
 * any work around it, was requested. A wait of the calling thread for interruptible work that an
 * interrupt wakes requests the stop the same way, without ending the wait. The workers then stop at
 * their next unit, the caller still waits for every one of them, and the join of interruptible work
 * whose stop was requested throws {@link InterruptedException}, even when every task completed: the
 * interrupt status was consumed by the request, so the call reports it, with the interrupt status
 * clear, and nothing the call started runs after it returns. A checked failure of a task (other than
 * {@link InterruptedException}) is then suppressed in that exception; an unchecked failure, a bug, is
 * rethrown as itself, with the interrupt status set again. Without a stop, failures are reported as
 * described above; a task's own {@link InterruptedException}, such as that of a read of a source, is
 * one of them. The work of the other forms never stops: their bands cannot throw
 * {@link InterruptedException}, so a pure computation (a resampling, a color conversion) runs to its
 * end and an interrupt that wakes a wait for it is kept in the status.
 *
 * <p>A thread that waits runs only bands of the call it waits in: inside interruptible work, those of the same
 * outermost interruptible work, whichever thread posted them, and outside any, those of other plain work. Its
 * interrupt therefore stops what it runs while it waits as it stops its own share, and the answer to it never
 * waits for a band of another operation, which may be long.
 *
 * <p>A wait of a codec's own inside interruptible work that cannot throw, such as a wavefront row waiting
 * for the row above, gives up once {@link #stopRequested()} is {@code true}, and turns an interrupt of the
 * thread that made the call into a stop request with {@link #stopOnInterrupt()}; the participant then aborts
 * the computation as for a failure, and the join reports the stop. {@link #captureInterruptibly} runs the
 * calling thread's own part of such a computation as interruptible work, so that the work it starts is
 * nested in it and stops with it. Work shared by several calls, which must never stop halfway, such as the
 * frames a decoder keeps in flight across its calls, runs outside any interruptible work
 * ({@link #capture}, {@link #startDetached}); its owner stops it between its units by its own means.
 *
 * @implNote This implementation keeps one process-wide set of at most {@link #THREADS} minus one
 * daemon platform threads (the caller being the remaining participant), started on
 * demand and stopped after {@link #IDLE_NANOS} without work, so an idle library holds
 * no threads and any number of concurrent callers never starts more. Threads that wait
 * free their processors, so the limit grows while they do: by one while a platform
 * thread other than a helper is parked in a wait of this class (a parked virtual thread
 * frees its carrier for other virtual threads instead), and by one for every helper
 * blocked in a wait declared with {@link #beginBlocking()}, such as a picture waiting for
 * the rows of its reference, up to {@link #THREADS} minus one more; so at most twice
 * {@link #THREADS} minus one helpers ever exist. Batches and started computations with
 * unclaimed work are posted on a first-in first-out board; an idle helper takes the
 * oldest one and claims its tasks until none are left. Helpers wake
 * only when there is work to claim, and a woken helper that finds the work already
 * claimed goes back to sleep, so nothing stale lingers on the board or keeps the inputs
 * of a finished operation reachable. A poster wakes only {@link #WAKE_FANOUT} helpers
 * itself and each helper it woke wakes {@link #WAKE_FANOUT} more while tasks remain
 * unclaimed, because a single unpark can cost tens of microseconds on some platforms and
 * the poster would otherwise spend that time, serially, once per helper before starting
 * its own share. Work runs on platform threads, never on the common
 * fork-join pool or on virtual threads, because it is pure computation that would pin a
 * carrier anyway.
 * <p>Callers are often virtual threads, which the JDK does not time-slice: a virtual
 * thread that parks gives its carrier to the next runnable virtual thread, and when every
 * carrier runs long computations it waits for one of them to finish before it runs
 * again. A thread that waits here therefore first runs other posted bands of its own call and
 * the computations it started before the work it waits for that no helper has claimed, then
 * spins, for up to {@link #YOUNG_SPIN_NANOS} when a young operation waits for its own
 * batch and {@link #SPIN_NANOS} otherwise, and parks only after that; a pipeline's
 * caller runs the first stage and a later stage only once every stage before it has
 * finished, so it never waits inside a stage.
 * <p>The carriers of the virtual threads are shared least attained service first: an
 * operation keeps its carrier through every {@link #checkpoint()} until it has computed
 * for its budget ({@link #YOUNG_NANOS} for one call, {@link #STREAM_YOUNG_NANOS} for the
 * calls of a stream), and from then on offers it every {@link #OLD_SLICE_NANOS}; a
 * virtual thread outside any operation offers it every {@link #SLICE_NANOS}. Short
 * operations therefore finish as if alone on their carrier while long ones share the
 * carriers left in short slices, which keeps the throughput of first-in first-out
 * scheduling and the latency of short operations of processor sharing. Codecs place
 * checkpoints between units of work (frames, macroblock rows), and every entry point of
 * this class is one.
 * <p>{@link #available()} counts, besides the busy helpers, one processor for every other
 * thread running an operation, or, for a young operation, for every other young one, so
 * speculative and pipelined work (which only changes how a result is computed, never the
 * result) runs only on processors the concurrent operations leave free, and young
 * operations keep it at the expense of long ones.
 */
public final class ParallelBands {
    /**
     * The most threads, the caller included, that run the tasks of the module at once, from the
     * {@code smalt.threads} system property, by default the number of available processors;
     * {@code 1} runs every task on the calling thread.
     */
    public static final int THREADS = Math.max(1, Integer.getInteger("smalt.threads",
            Runtime.getRuntime().availableProcessors()));

    /**
     * The number of helper threads the module runs, shared by every operation: {@link #THREADS}
     * minus the calling thread; {@link #limit()} lets more run while threads wait.
     */
    private static final int HELPERS = THREADS - 1;

    /**
     * The number of platform threads, other than helpers, parked in a wait of this class.
     */
    private static final AtomicInteger PARKED = new AtomicInteger();

    /**
     * The number of helpers blocked in a wait declared with {@link #beginBlocking()}.
     */
    private static final AtomicInteger BLOCKED = new AtomicInteger();

    /**
     * The most helpers one banded picture operation asks for, which bounds its band count.
     */
    private static final int MAX_BAND_HELPERS = 7;

    /**
     * The number of helpers a banded operation asks for, from zero to {@link #MAX_BAND_HELPERS}:
     * one less than the number of available processors, or than {@link #THREADS} when that is
     * smaller.
     */
    private static final int BAND_HELPERS = Math.clamp(Math.min(Runtime.getRuntime().availableProcessors(), THREADS) - 1,
            0, MAX_BAND_HELPERS);

    /**
     * The most stages of a pipeline.
     */
    private static final int MAX_STAGES = 31;

    /**
     * The smallest amount of work, in output samples, worth splitting across threads.
     */
    public static final long MIN_PARALLEL_WORK = 1L << 19;

    /**
     * The nanoseconds an idle helper waits for work before it stops: the consecutive frames of a
     * video keep the helpers alive, while a library that has finished its work holds no threads a
     * second later.
     */
    private static final long IDLE_NANOS = TimeUnit.SECONDS.toNanos(1);

    /**
     * The nanoseconds a waiting thread with nothing to help with spins before it parks: longer
     * than a park and unpark round trip, shorter than a band of the smallest operation worth
     * splitting.
     */
    private static final long SPIN_NANOS = TimeUnit.MICROSECONDS.toNanos(50);

    /**
     * The nanoseconds a virtual thread running a young {@link Operation} spins before it parks
     * while it waits for its own batch: long enough to cover a band a helper runs for it, since
     * once unparked it may wait for a carrier behind every other runnable virtual thread.
     */
    private static final long YOUNG_SPIN_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    /**
     * The most helpers one poster or one woken helper wakes itself: the others are woken in turn
     * by the helpers it woke, so that a poster does not spend a batch's critical path on a dozen
     * unparks.
     */
    private static final int WAKE_FANOUT = 2;

    /**
     * The most computations a waiting thread runs for others on top of each other, which bounds
     * the stack a chain of waits can build.
     */
    private static final int MAX_HELP_DEPTH = 2;

    /**
     * The nanoseconds a virtual thread outside any {@link Operation} computes between two offers of
     * its carrier to other virtual threads.
     */
    private static final long SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    /**
     * The budget of the operation of a single call ({@link #operation()}): the computing time, in
     * nanoseconds, it attains before its thread starts offering its carrier to other virtual
     * threads. Calls shorter than this run to the end once they have a carrier.
     */
    private static final long YOUNG_NANOS = TimeUnit.MILLISECONDS.toNanos(150);

    /**
     * The budget of the operation of a stream of calls ({@link Operation#Operation()}), larger
     * than {@link #YOUNG_NANOS} because each call of a stream, such as the decoding of one frame,
     * is short and its caller waits for every one: a short clip decodes within it.
     */
    private static final long STREAM_YOUNG_NANOS = TimeUnit.MILLISECONDS.toNanos(400);

    /**
     * The nanoseconds a virtual thread running an {@link Operation} that has used up its budget
     * computes between two offers of its carrier.
     */
    private static final long OLD_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    /**
     * The state of each thread: its operation, its time slice and how deep it helps others.
     */
    private static final ThreadLocal<Local> LOCAL = ThreadLocal.withInitial(Local::new);

    /**
     * The number of threads running an {@link Operation}.
     */
    private static final AtomicInteger ACTIVE = new AtomicInteger();

    /**
     * The number of threads running an {@link Operation} that has not used up its budget, as far
     * as their last checkpoint knows.
     */
    private static final AtomicInteger YOUNG_ACTIVE = new AtomicInteger();

    /**
     * The number that orders posted work, increasing with every post.
     */
    private static final AtomicLong SEQUENCE = new AtomicLong();

    /**
     * The kind of batch posted by {@link #run}: short independent bands that a waiting thread may
     * run when they belong to the call it waits in.
     */
    private static final int BANDS = 0;

    /**
     * The kind of batch posted by {@link #invokeAll}: independent computations, possibly long.
     */
    private static final int TASKS = 1;

    /**
     * The kind of batch posted by {@link #pipeline}: stages that may wait for earlier ones.
     */
    private static final int STAGES = 2;

    /**
     * The batches and started computations that may still have unclaimed work, oldest first.
     */
    private static final ConcurrentLinkedQueue<Work> BOARD = new ConcurrentLinkedQueue<>();

    /**
     * The number of batches and started computations ever posted on {@link #BOARD}, counted after
     * each is posted: posted work is only ever claimed, never released, so a waiting thread whose
     * last look at the board found nothing to help with looks again only once this has changed.
     */
    private static final AtomicLong POSTED = new AtomicLong();

    /**
     * Guards {@link #IDLE}, {@link #idleCount}, {@link #started} and {@link #created}.
     */
    private static final Object LOCK = new Object();

    /**
     * The sleeping helpers, the most recently idle first.
     */
    private static final ArrayDeque<Helper> IDLE = new ArrayDeque<>();

    /**
     * The number of sleeping helpers, readable without {@link #LOCK}.
     */
    private static volatile int idleCount;

    /**
     * The number of live helper threads, readable without {@link #LOCK}.
     */
    private static volatile int started;

    /**
     * The number of helpers running or claiming a task.
     */
    private static final AtomicInteger BUSY = new AtomicInteger();

    /**
     * The number of helper threads created so far, which numbers their names.
     */
    private static int created;

    /**
     * Prevents instantiation.
     */
    private ParallelBands() {
        throw new AssertionError();
    }

    /**
     * Computes one band of an operation, or one stage of a pipeline.
     *
     * @param <X> the checked exception the band may throw, or {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface Band<X extends Exception> {
        /**
         * Computes the band.
         *
         * @param index the index of the band, from zero to the band count minus one
         * @throws X if the band fails
         */
        void run(int index) throws X;
    }

    /**
     * Computes a result that a helper thread may compute.
     *
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw, or {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface Task<T, X extends Exception> {
        /**
         * Computes the result.
         *
         * @return the result, possibly {@code null}
         * @throws X if the computation fails
         */
        T call() throws X;
    }

    /**
     * Runs a computation without a result that a helper thread may run.
     *
     * @param <X> the checked exception the computation may throw, or {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface Action<X extends Exception> {
        /**
         * Runs the computation.
         *
         * @throws X if the computation fails
         */
        void run() throws X;
    }

    /**
     * Computes one band of an operation, or one stage of a pipeline, that stops when its call is interrupted.
     *
     * @param <X> the checked exception the band may throw, other than {@link InterruptedException}, or
     * {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface InterruptibleBand<X extends Exception> {
        /**
         * Computes the band, calling {@link #checkStop()} at the boundaries of its units of work.
         *
         * @param index the index of the band, from zero to the band count minus one
         * @throws X if the band fails
         * @throws InterruptedException if the computation was stopped
         */
        void run(int index) throws X, InterruptedException;
    }

    /**
     * Computes a result that a helper thread may compute, and that stops when its call is interrupted.
     *
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}, or
     * {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface InterruptibleTask<T, X extends Exception> {
        /**
         * Computes the result, calling {@link #checkStop()} at the boundaries of its units of work.
         *
         * @return the result, possibly {@code null}
         * @throws X if the computation fails
         * @throws InterruptedException if the computation was stopped
         */
        T call() throws X, InterruptedException;
    }

    /**
     * Runs a computation without a result that a helper thread may run, and that stops when its call is
     * interrupted.
     *
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}, or
     * {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface InterruptibleAction<X extends Exception> {
        /**
         * Runs the computation, calling {@link #checkStop()} at the boundaries of its units of work.
         *
         * @throws X if the computation fails
         * @throws InterruptedException if the computation was stopped
         */
        void run() throws X, InterruptedException;
    }

    /**
     * Computes without a result from an input of any kind, and stops when its call is interrupted.
     *
     * @param <X> the exception of a failed read, or {@link RuntimeException} for none
     * @param <Y> the exception of an interrupted wait for the input, or {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface InputAction<X extends Exception, Y extends Exception> {
        /**
         * Runs the computation, calling {@link #checkStop()} at the boundaries of its units of work.
         *
         * @throws X if reading the input fails
         * @throws MediaException if the content is invalid, unsupported or over a limit
         * @throws Y if the thread is interrupted while it waits for the input
         * @throws InterruptedException if the computation was stopped
         */
        void run() throws X, MediaException, Y, InterruptedException;
    }

    /**
     * Computes one band of an operation that reads an input of any kind, and stops when its call is interrupted.
     *
     * @param <X> the exception of a failed read, or {@link RuntimeException} for none
     * @param <Y> the exception of an interrupted wait for the input, or {@link RuntimeException} for none
     */
    @FunctionalInterface
    public interface InputBand<X extends Exception, Y extends Exception> {
        /**
         * Runs the band, calling {@link #checkStop()} at the boundaries of its units of work.
         *
         * @param index the band index, from zero
         * @throws X if reading the input fails
         * @throws MediaException if the content is invalid, unsupported or over a limit
         * @throws Y if the thread is interrupted while it waits for the input
         * @throws InterruptedException if the computation was stopped
         */
        void run(int index) throws X, MediaException, Y, InterruptedException;
    }

    /**
     * Ends a unit of work of a computation that stops when its call is interrupted: throws if the call was
     * interrupted, and otherwise returns at once.
     *
     * <p>On the thread that made the call (not a helper, nor a thread running another call's work while it
     * waits; a band of the same call is work of the call whichever thread posted it), this reads and clears the
     * interrupt status; when it was set, it requests the stop of the outermost interruptible work of the call, so
     * that every worker of the call stops at its next unit, and throws. On every thread it throws once the stop of
     * the interruptible work it runs, or of any work around it, was requested. Outside any interruptible work it only
     * reads and clears the interrupt status of the calling thread. Codecs call it at the boundaries of their units of
     * work (a row or tile of a picture, a band, a picture of a group, a block of audio), in their drivers, never in a
     * kernel.
     *
     * @throws InterruptedException if the call was interrupted; the interrupt status is then clear
     */
    public static void checkStop() throws InterruptedException {
        var local = LOCAL.get();
        var stop = local.stop;
        if (!local.foreign && (Thread.interrupted() || local.countdown > 0 && --local.countdown == 0
                || local.signaled())) {
            if (stop != null) {
                stop.requestRoot();
            }
            throw new InterruptedException("the computation was interrupted");
        }
        if (stop != null && stop.requested()) {
            throw new InterruptedException("the computation was stopped");
        }
    }

    /**
     * Arms the calling thread so that its {@code checks}-th following call of {@link #checkStop()} acts as if the
     * thread had been interrupted just before it, and so throws {@link InterruptedException}: a test hook that
     * interrupts a codec call at an exact unit of work, whatever the timing.
     *
     * <p>Only the calls the thread makes for its own calls count, not those of the helpers that run its work nor those
     * it makes while it runs another call's work. Arming again replaces the count left; {@link #disarm()} ends it.
     *
     * @param checks the number of the call that interrupts, from 1
     * @throws IllegalArgumentException if {@code checks} is not positive
     */
    public static void interruptAt(int checks) {
        LOCAL.get().countdown = Checks.positive("checks", checks);
    }

    /**
     * Ends the count armed by {@link #interruptAt(int)} on the calling thread.
     *
     * @return the number of calls of {@link #checkStop()} that were still left before the interrupt, or 0 when it
     * happened or nothing was armed
     */
    public static int disarm() {
        var local = LOCAL.get();
        var left = local.countdown;
        local.countdown = 0;
        return left;
    }

    /**
     * Returns whether the interruptible work the calling thread runs, or any work around it, was asked to stop.
     *
     * <p>A wait inside such work that cannot throw (a wavefront waiting for the row above) polls this to give
     * up its wait; the computation then reaches {@link #checkStop()} or the join of the work, which throws.
     * This does not read the interrupt status, but a {@link StopSignal} of the calling thread requests the stop here.
     *
     * @return {@code true} once a stop of the work was requested
     */
    public static boolean stopRequested() {
        var local = LOCAL.get();
        heedSignal(local, null);
        return local.stop != null && local.stop.requested();
    }

    /**
     * Makes the calls of the calling thread answer a stop signal as they answer an interrupt, until the returned scope
     * is closed: once {@link StopSignal#request()} is called, from any thread, the computation the thread runs stops
     * at its next unit of work with {@link InterruptedException}. The signal is delivered once, as an interrupt is.
     *
     * <p>Unlike an interrupt, the signal leaves the interrupt status of the thread alone and ends no wait outside this
     * class, such as one for a source or sink. {@link StopSignal#delivered()} tells whether the signal or an interrupt
     * ended the work. A nested scope hides the signal of the one around it.
     *
     * @param signal the signal, used by one scope only
     * @return the scope to close, on the calling thread, when its work ends
     */
    public static SignalScope heed(StopSignal signal) {
        var local = LOCAL.get();
        var scope = new SignalScope(local, local.signal);
        signal.thread = Thread.currentThread();
        local.signal = signal;
        return scope;
    }

    /**
     * Returns whether the calls of the calling thread answer a stop signal now: the thread runs inside the scope that
     * {@link #heed(StopSignal)} opened for it, that no nested scope hides, and outside a part of its call that no
     * interrupt ends.
     *
     * @param signal the signal to look for
     * @return {@code true} if a request of the signal would stop the calls of the thread
     */
    public static boolean heeds(StopSignal signal) {
        var local = LOCAL.get();
        return !local.foreign && local.signal == signal;
    }

    /**
     * Delivers a stop signal to a wait of the calling thread outside this class, such as a read from a source: when
     * the thread {@linkplain #heeds(StopSignal) heeds} the signal and its request was not delivered yet, the request
     * counts as seen, as a unit of work that throws for it does, and is not seen again.
     *
     * @param signal the signal to deliver
     * @return {@code true} if the request was delivered by this call, so that the wait ends with
     * {@link InterruptedException}
     */
    public static boolean deliver(StopSignal signal) {
        var local = LOCAL.get();
        return !local.foreign && local.signal == signal && local.signaled();
    }

    /**
     * Requests the stop of the interruptible work the calling thread runs or waits for once its signal was requested.
     *
     * @param local the state of the calling thread
     * @param waited the stop request of the interruptible work waited for, or {@code null}
     */
    private static void heedSignal(Local local, Stop waited) {
        var target = waited != null ? waited : local.stop;
        if (target != null && !local.foreign && local.signaled()) {
            target.requestRoot();
        }
    }

    /**
     * Clears the interrupt status after a pause of a wait for work of the module and requests the stop of that work
     * when the thread was interrupted or its signal was requested.
     *
     * @param waited the stop request of the interruptible work waited for, or {@code null} for plain work
     * @return {@code true} when the thread was interrupted and nothing consumed it, so that the caller sets the
     * interrupt status again once the wait is over
     */
    private static boolean keepsInterrupt(Stop waited) {
        if (Thread.interrupted()) {
            return !stopOnInterrupt(waited);
        }
        heedSignal(LOCAL.get(), waited);
        return false;
    }

    /**
     * Handles an interrupt that woke a wait of the calling thread inside work of the module, such as a wavefront
     * waiting for the row above: on the thread that made the call, inside interruptible work, the interrupt
     * requests the stop of the outermost interruptible work of the call, as {@link #checkStop()} does, and is
     * consumed by it.
     *
     * <p>A wait that cannot throw parks, clears the interrupt status when a park returns with it set, and calls
     * this: when it returns {@code true} the wait sees {@link #stopRequested()} and gives up, and the computation
     * then reaches {@link #checkStop()} or the join of the work, which throws; when it returns {@code false} (a
     * helper, a thread running another call's work, or a thread outside interruptible work) the wait goes on and
     * sets the interrupt status again once it is over, as {@link Uninterruptible} describes.
     *
     * @return {@code true} when the interrupt was consumed by a stop request, {@code false} when the caller keeps it
     */
    public static boolean stopOnInterrupt() {
        return stopOnInterrupt(null);
    }

    /**
     * Offers the carrier of a virtual calling thread to the other virtual threads waiting for one
     * when the thread has computed long enough: never while its operation is within its budget,
     * every {@link #OLD_SLICE_NANOS} once the operation has used it up, and every
     * {@link #SLICE_NANOS} outside any operation.
     *
     * <p>The JDK does not time-slice virtual threads: one that computes keeps its carrier until it
     * parks or ends, so when more virtual threads compute than there are carriers, a short
     * operation can wait for long ones to finish before it even starts. Codecs call this between
     * units of work, such as frames and macroblock rows, and every entry point of this class calls
     * it, so that long operations share the carriers in short slices while short ones run through.
     * On a platform thread, and when no other virtual thread is waiting, it returns at once.
     */
    public static void checkpoint() {
        if (!Thread.currentThread().isVirtual()) {
            return;
        }
        var local = LOCAL.get();
        var now = System.nanoTime();
        long slice;
        if (local.depth > 0) {
            if (local.attain(now) < local.operation.budget) {
                return;
            }
            slice = OLD_SLICE_NANOS;
        } else {
            slice = SLICE_NANOS;
        }
        if (now - local.sliceStart < slice) {
            return;
        }
        Thread.yield();
        var resumed = System.nanoTime();
        local.sliceStart = resumed;
        local.mark = resumed;
    }

    /**
     * Enters a new operation on the calling thread, until the returned scope is closed.
     *
     * <p>Codecs and picture operations wrap each public call in an operation. The operation
     * accumulates the time the calling thread computes inside it, excluding the time it waits;
     * while that time is within {@link #YOUNG_NANOS} the thread keeps its carrier at every
     * {@link #checkpoint()}, and afterwards it offers its carrier often, so short operations finish
     * without waiting behind long ones. Inside another operation of the same thread, the call
     * continues that operation.
     *
     * @return the scope to close, on the calling thread, when the call returns
     */
    public static Scope operation() {
        var local = LOCAL.get();
        if (local.depth == 0) {
            local.single.attained = 0;
        }
        return local.enter(local.single);
    }

    /**
     * Enters an operation that continues across calls on the calling thread, until the returned
     * scope is closed.
     *
     * <p>A decoder of a stream of frames enters its own {@link Operation} on each call, so the
     * computing time of the whole stream decides how long it keeps its carrier, as
     * {@link #operation()} describes. Inside another operation of the same thread, the call
     * continues that operation.
     *
     * @param operation the operation, used by one thread at a time
     * @return the scope to close, on the calling thread, when the call returns
     */
    public static Scope operation(Operation operation) {
        return LOCAL.get().enter(operation);
    }

    /**
     * Returns whether tasks may run on several threads.
     *
     * @return {@code true} when {@link #THREADS} exceeds 1
     */
    public static boolean enabled() {
        return HELPERS > 0;
    }

    /**
     * Returns how many helpers could start a task right now without taking a processor from
     * concurrent operations: the helpers not running a task, less one for every other thread
     * running an operation, or, when the caller runs a young operation (one within its budget),
     * less one for every other young operation only.
     *
     * <p>The value is a snapshot that other threads may change at once; callers use it only to
     * choose between ways of computing the same result, such as how many speculative computations
     * to start or whether to pipeline, never for correctness.
     *
     * @return the number of available helpers, from zero to {@link #THREADS} minus one
     */
    public static int available() {
        if (HELPERS == 0) {
            return 0;
        }
        var local = LOCAL.get();
        var others = local.counted ? YOUNG_ACTIVE.get() - 1 : ACTIVE.get() - (local.depth > 0 ? 1 : 0);
        return Math.clamp(Math.min(HELPERS - BUSY.get(), HELPERS - others), 0, HELPERS);
    }

    /**
     * Returns how many helpers are not running a task right now, whatever the concurrent
     * operations: the helpers that would claim posted work at once.
     *
     * <p>Unlike {@link #available()}, this does not leave processors to other operations; callers
     * use it to decide who runs work that has to run anyway, never to start speculative work. The
     * value is a snapshot that other threads may change at once.
     *
     * @return the number of idle helpers, from zero to {@link #THREADS} minus one
     */
    public static int idle() {
        return HELPERS == 0 ? 0 : Math.clamp(HELPERS - BUSY.get(), 0, HELPERS);
    }

    /**
     * The computing time of a sequence of calls that form one operation, such as the frames a
     * decoder decodes; see {@link #operation(Operation)}. The calls of an operation run one at a
     * time.
     */
    public static final class Operation {
        /**
         * The computing time, in nanoseconds, the operation attains before its thread starts
         * offering its carrier to other virtual threads.
         */
        private final long budget;

        /**
         * The nanoseconds the operation has computed so far.
         */
        private long attained;

        /**
         * Creates the operation of a stream of calls, which keeps its carrier for
         * {@link #STREAM_YOUNG_NANOS}.
         */
        public Operation() {
            this(STREAM_YOUNG_NANOS);
        }

        /**
         * Creates an operation that has not computed yet.
         *
         * @param budget the computing time, in nanoseconds, before the operation offers its
         * carrier
         */
        private Operation(long budget) {
            this.budget = budget;
        }
    }

    /**
     * The scope of a call inside an operation, closed when the call returns.
     */
    public sealed interface Scope extends AutoCloseable permits Local {
        /**
         * Leaves the operation, or the nested call of it.
         */
        @Override
        void close();
    }

    /**
     * The state of one thread.
     */
    private static final class Local implements Scope {
        /**
         * The operation of a single call, reused by every {@link #operation()} of the thread.
         */
        private final Operation single = new Operation(YOUNG_NANOS);

        /**
         * The operation the thread runs, or {@code null} outside any.
         */
        private Operation operation;

        /**
         * The number of nested scopes the thread is in.
         */
        private int depth;

        /**
         * The {@link System#nanoTime()} from which the thread computes for {@link #operation}
         * without having accounted it yet.
         */
        private long mark;

        /**
         * The {@link System#nanoTime()} at which the thread last obtained its carrier.
         */
        private long sliceStart = System.nanoTime();

        /**
         * The number of computations the thread runs for others while waiting.
         */
        private int helpDepth;

        /**
         * The value of {@link #POSTED} when the thread last looked at the board and found nothing
         * to help with, or {@code -1}.
         */
        private long idlePosted = -1;

        /**
         * The sequence number the thread waited for when it last looked at the board and found
         * nothing to help with.
         */
        private long idleBefore;

        /**
         * Whether the thread counts in {@link #YOUNG_ACTIVE}.
         */
        private boolean counted;

        /**
         * Whether the thread is a helper.
         */
        private boolean helper;

        /**
         * The stop request of the interruptible work the thread runs, or of the work around the plain work it
         * runs, or {@code null} outside any.
         */
        private Stop stop;

        /**
         * Whether the thread runs work that its own interrupt status does not concern: work of another call, the work
         * of any call on a helper, or a part of its own call that no interrupt ends ({@link #shielded}).
         */
        private boolean foreign;

        /**
         * The number of {@link #checkStop()} calls of the thread left before the one that finds the thread
         * interrupted, armed by {@link #interruptAt(int)}, or 0 when none is armed.
         */
        private int countdown;

        /**
         * The signal the calls of the thread answer, set by {@link #heed(StopSignal)}, or {@code null}.
         */
        private StopSignal signal;

        /**
         * {@return whether the stop of the calls of the thread was requested through {@link #signal}} This delivers
         * the signal, which is not seen again, as reading the interrupt status clears it.
         */
        private boolean signaled() {
            if (signal == null || signal.delivered || !signal.requested) {
                return false;
            }
            signal.delivered = true;
            return true;
        }

        /**
         * Creates the state of a thread outside any operation.
         */
        private Local() {
        }

        /**
         * Enters an operation, or a nested call when the thread already runs one.
         *
         * @param entered the operation
         * @return this scope
         */
        private Scope enter(Operation entered) {
            if (depth++ == 0) {
                operation = entered;
                mark = System.nanoTime();
                ACTIVE.incrementAndGet();
                if (entered.attained < entered.budget) {
                    counted = true;
                    YOUNG_ACTIVE.incrementAndGet();
                }
            }
            return this;
        }

        /**
         * Accounts the computing time since {@link #mark} to the operation and returns its total.
         *
         * @param now the current {@link System#nanoTime()}
         * @return the nanoseconds the operation has computed
         */
        private long attain(long now) {
            var current = operation;
            current.attained += now - mark;
            mark = now;
            if (counted && current.attained >= current.budget) {
                counted = false;
                YOUNG_ACTIVE.decrementAndGet();
            }
            return current.attained;
        }

        /**
         * Returns whether the thread is a virtual thread running an operation still within its
         * budget.
         *
         * @param now the current {@link System#nanoTime()}
         * @return {@code true} for a young operation on a virtual thread
         */
        private boolean young(long now) {
            return depth > 0 && operation.attained + (now - mark) < operation.budget && Thread.currentThread().isVirtual();
        }

        /**
         * Accounts the computing time up to a wait that is about to begin.
         *
         * @param now the current {@link System#nanoTime()}
         */
        private void pauseAt(long now) {
            if (depth > 0) {
                attain(now);
            }
        }

        /**
         * Restarts the accounting after a wait.
         *
         * @param now the current {@link System#nanoTime()}
         */
        private void resumeAt(long now) {
            mark = now;
            sliceStart = now;
        }

        @Override
        public void close() {
            if (--depth == 0) {
                attain(System.nanoTime());
                operation = null;
                ACTIVE.decrementAndGet();
                if (counted) {
                    counted = false;
                    YOUNG_ACTIVE.decrementAndGet();
                }
            }
        }
    }

    /**
     * A request, made from any thread, to stop the work another thread runs inside {@link #heed(StopSignal)}.
     */
    public static final class StopSignal {
        /**
         * Whether the stop was requested.
         */
        private volatile boolean requested;

        /**
         * The thread that heeds the signal, or {@code null} before one does.
         */
        private volatile Thread thread;

        /**
         * Whether the thread saw the request; written and read by that thread only.
         */
        private boolean delivered;

        /**
         * Constructs a signal that is not requested.
         */
        public StopSignal() {
        }

        /**
         * Requests the stop, and wakes the thread that heeds the signal if it waits for work of the module.
         */
        public void request() {
            requested = true;
            LockSupport.unpark(thread);
        }

        /**
         * {@return whether the stop was requested}
         */
        public boolean requested() {
            return requested;
        }

        /**
         * Returns whether a computation of the thread that heeds the signal saw the request, so that an
         * {@link InterruptedException} it threw since then stands for the signal. Called by that thread.
         *
         * @return {@code true} once a unit of work or a wait saw the request
         */
        public boolean delivered() {
            return delivered;
        }
    }

    /**
     * The scope in which the calls of a thread answer a {@link StopSignal}.
     */
    public static final class SignalScope implements AutoCloseable {
        private final Local local;
        private final StopSignal outer;

        private SignalScope(Local local, StopSignal outer) {
            this.local = local;
            this.outer = outer;
        }

        /**
         * Makes the calls of the thread answer the signal of the scope around this one again, if any.
         */
        @Override
        public void close() {
            local.signal = outer;
        }
    }

    /**
     * The stop request of a piece of interruptible work, nested in the stop request of the work around it.
     */
    private static final class Stop {
        /**
         * The stop request of the work around this work, or {@code null} for outermost work.
         */
        private final Stop parent;

        /**
         * Whether the stop of this work was requested.
         */
        private volatile boolean requested;

        /**
         * Creates the stop request of work nested in other work.
         *
         * @param parent the stop request of the work around it, or {@code null}
         */
        Stop(Stop parent) {
            this.parent = parent;
        }

        /**
         * {@return whether the stop of this work, or of any work around it, was requested}
         */
        boolean requested() {
            for (var stop = this; stop != null; stop = stop.parent) {
                if (stop.requested) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Requests the stop of this work only.
         */
        void request() {
            requested = true;
        }

        /**
         * Requests the stop of the outermost work around this work, and so of every work nested in it.
         */
        void requestRoot() {
            root(this).requested = true;
        }

        /**
         * Returns the stop request of the outermost interruptible work around a piece of work, which identifies the
         * call the work belongs to.
         *
         * @param stop the stop request the work runs under, or {@code null} for work outside interruptible work
         * @return the outermost stop request, or {@code null} when {@code stop} is
         */
        static Stop root(Stop stop) {
            var root = stop;
            while (root != null && root.parent != null) {
                root = root.parent;
            }
            return root;
        }
    }

    /**
     * Handles an interrupt that woke a wait of the calling thread for work of the module: when the thread made the
     * call the work belongs to and the work, or the work the thread runs, is interruptible, requests the stop of
     * the outermost work of the call, which consumes the interrupt.
     *
     * @param waited the stop request of the interruptible work waited for, or {@code null} for plain work
     * @return {@code true} when the interrupt was consumed by a stop request, {@code false} when the caller keeps it
     * to set the status again once the wait is over
     */
    private static boolean stopOnInterrupt(Stop waited) {
        var local = LOCAL.get();
        if (local.foreign) {
            return false;
        }
        var target = waited != null ? waited : local.stop;
        if (target == null) {
            return false;
        }
        target.requestRoot();
        return true;
    }

    /**
     * Returns the number of bands to split a picture operation into.
     *
     * @param units the number of indivisible units (rows or row groups) of the operation
     * @param work the amount of work of the operation, in output samples
     * @return the band count: one when the operation should run on the calling thread, otherwise
     * at most one band per participating thread and per unit
     */
    public static int bands(int units, long work) {
        if (BAND_HELPERS == 0 || work < MIN_PARALLEL_WORK || units < 2) {
            return 1;
        }
        return (int) Math.min(units, Math.min(BAND_HELPERS + 1L, Math.max(2L, work / MIN_PARALLEL_WORK)));
    }

    /**
     * Returns the first unit of a band when {@code units} units are split into {@code bands}
     * contiguous bands of nearly equal size.
     *
     * @param band the band index, from zero to {@code bands}
     * @param bands the number of bands
     * @param units the number of units
     * @return the first unit of the band, or {@code units} for {@code band == bands}
     */
    public static int start(int band, int bands, int units) {
        return (int) ((long) band * units / bands);
    }

    /**
     * Runs the bands of an operation and returns when all have completed.
     *
     * <p>With a single band, or without helper threads, the bands run on the calling thread in
     * index order. Otherwise the calling thread and up to {@code bands - 1} helpers claim bands in
     * index order until none are left. Either way every band runs to completion and the failures
     * are rethrown as the class documentation describes. Bands must not wait for one another.
     *
     * @param bands the number of bands, positive
     * @param band the computation of one band
     * @param <X> the checked exception a band may throw
     * @throws X if a band throws it, and it is the failure of the first failing band
     * @throws RuntimeException if the first failing band threw one
     * @throws Error if the first failing band threw one
     */
    public static <X extends Exception> void run(int bands, Band<X> band) throws X {
        checkpoint();
        if (bands <= 1 || HELPERS == 0) {
            ParallelBands.<X>rethrow(runInline(bands, band, false));
            return;
        }
        ParallelBands.<X>rethrow(execute(new Batch(bands, band, BANDS, false)));
    }

    /**
     * Runs the bands of an operation that stops when its call is interrupted, as {@link #run(int, Band)} does.
     *
     * <p>A band stops at the next unit at which it calls {@link #checkStop()} once the stop is requested; on the
     * calling thread alone, the bands after a band that stopped do not run. The class documentation describes
     * the stop.
     *
     * @param bands the number of bands, positive
     * @param band the computation of one band
     * @param <X> the checked exception a band may throw, other than {@link InterruptedException}
     * @throws X if a band throws it, and it is the failure of the first failing band
     * @throws RuntimeException if the first failing band threw one
     * @throws Error if the first failing band threw one
     * @throws InterruptedException if the call was interrupted, or a band threw it
     */
    public static <X extends Exception> void runInterruptibly(int bands, InterruptibleBand<X> band)
            throws X, InterruptedException {
        checkpoint();
        checkStop();
        Band<Exception> body = band::run;
        if (bands <= 1 || HELPERS == 0) {
            ParallelBands.<X>rethrowInterruptibly(runInline(bands, body, true), null);
            return;
        }
        var batch = new Batch(bands, body, BANDS, true);
        ParallelBands.<X>rethrowInterruptibly(execute(batch), batch.stop);
    }

    /**
     * Runs the bands of an operation that read an input of any kind and stop when their call is interrupted, as
     * {@link #runInterruptibly(int, InterruptibleBand)} does.
     *
     * @param bands the number of bands, positive
     * @param band the computation of one band
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait for the input
     * @throws X if reading the input fails, and it is the failure of the first failing band
     * @throws MediaException if a band throws one, and it is the failure of the first failing band
     * @throws RuntimeException if the first failing band threw one
     * @throws Error if the first failing band threw one
     * @throws Y if a band is interrupted while it waits for the input, and that is the failure of the first
     * failing band
     * @throws InterruptedException if the call was interrupted
     */
    public static <X extends Exception, Y extends Exception> void runInput(int bands, InputBand<X, Y> band)
            throws X, MediaException, Y, InterruptedException {
        checkpoint();
        checkStop();
        Band<Exception> body = band::run;
        if (bands <= 1 || HELPERS == 0) {
            ParallelBands.<X, Y>rethrowInput(runInline(bands, body, true), null);
            return;
        }
        var batch = new Batch(bands, body, BANDS, true);
        ParallelBands.<X, Y>rethrowInput(execute(batch), batch.stop);
    }

    /**
     * Runs the stages of a pipeline and returns when all have completed.
     *
     * <p>Stage {@code k} may wait for the progress of any stage before it, never for a later one.
     * The calling thread runs the first stage, and a later stage only once every stage before it
     * has finished, so none of the stages it runs ever waits; helpers take the other stages in
     * order and run them alongside. With one stage, or without helper threads, the stages run on
     * the calling thread in order. Every stage runs to completion and the failures are rethrown as
     * the class documentation describes.
     *
     * @param stages the number of stages, from 1 to 31
     * @param stage the computation of one stage
     * @param <X> the checked exception a stage may throw
     * @throws IllegalArgumentException if {@code stages} is out of range
     * @throws X if a stage throws it, and it is the failure of the first failing stage
     * @throws RuntimeException if the first failing stage threw one
     * @throws Error if the first failing stage threw one
     */
    public static <X extends Exception> void pipeline(int stages, Band<X> stage) throws X {
        checkStages(stages);
        checkpoint();
        if (stages == 1 || HELPERS == 0) {
            ParallelBands.<X>rethrow(runInline(stages, stage, false));
            return;
        }
        ParallelBands.<X>rethrow(execute(new Batch(stages, stage, STAGES, false)));
    }

    /**
     * Runs the stages of a pipeline that stops when its call is interrupted, as {@link #pipeline(int, Band)}
     * does.
     *
     * <p>A stage that waits for an earlier one gives up its wait once {@link #stopRequested()} is {@code true}
     * and throws {@link InterruptedException}, since the stage it waits for may have stopped. The class
     * documentation describes the stop.
     *
     * @param stages the number of stages, from 1 to 31
     * @param stage the computation of one stage
     * @param <X> the checked exception a stage may throw, other than {@link InterruptedException}
     * @throws IllegalArgumentException if {@code stages} is out of range
     * @throws X if a stage throws it, and it is the failure of the first failing stage
     * @throws RuntimeException if the first failing stage threw one
     * @throws Error if the first failing stage threw one
     * @throws InterruptedException if the call was interrupted, or a stage threw it
     */
    public static <X extends Exception> void pipelineInterruptibly(int stages, InterruptibleBand<X> stage)
            throws X, InterruptedException {
        checkStages(stages);
        checkpoint();
        checkStop();
        Band<Exception> body = stage::run;
        if (stages == 1 || HELPERS == 0) {
            ParallelBands.<X>rethrowInterruptibly(runInline(stages, body, true), null);
            return;
        }
        var batch = new Batch(stages, body, STAGES, true);
        ParallelBands.<X>rethrowInterruptibly(execute(batch), batch.stop);
    }

    /**
     * Checks the stage count of a pipeline.
     *
     * @param stages the number of stages
     * @throws IllegalArgumentException if {@code stages} is not from 1 to 31
     */
    private static void checkStages(int stages) {
        if (stages < 1 || stages > MAX_STAGES) {
            throw new IllegalArgumentException("stages out of range: " + stages);
        }
    }

    /**
     * Runs independent computations and returns their results in submission order.
     *
     * <p>Every computation runs to completion, even when an earlier one fails; the caller takes
     * part, so the computations may themselves call this class. The computations must not wait
     * for one another. The failures are rethrown as the class documentation describes.
     *
     * @param tasks the computations
     * @param <T> the result type
     * @param <X> the checked exception a computation may throw
     * @return the results, index for index, in an unmodifiable list that may hold {@code null}
     * @throws X if a computation throws it, and it is the failure of the first failing computation
     * @throws RuntimeException if the first failing computation threw one
     * @throws Error if the first failing computation threw one
     */
    @SuppressWarnings("unchecked")
    public static <T, X extends Exception> List<T> invokeAll(List<? extends Task<? extends T, ? extends X>> tasks)
            throws X {
        checkpoint();
        var count = tasks.size();
        var results = new Object[count];
        Band<Exception> body = index -> results[index] = tasks.get(index).call();
        ParallelBands.<X>rethrow(count <= 1 || HELPERS == 0 ? runInline(count, body, false)
                : execute(new Batch(count, body, TASKS, false)));
        return (List<T>) Collections.unmodifiableList(Arrays.asList(results));
    }

    /**
     * Runs independent computations that stop when their call is interrupted, and returns their results in
     * submission order, as {@link #invokeAll(List)} does.
     *
     * @param tasks the computations
     * @param <T> the result type
     * @param <X> the checked exception a computation may throw, other than {@link InterruptedException}
     * @return the results, index for index, in an unmodifiable list that may hold {@code null}
     * @throws X if a computation throws it, and it is the failure of the first failing computation
     * @throws RuntimeException if the first failing computation threw one
     * @throws Error if the first failing computation threw one
     * @throws InterruptedException if the call was interrupted, or a computation threw it
     */
    @SuppressWarnings("unchecked")
    public static <T, X extends Exception> List<T> invokeAllInterruptibly(
            List<? extends InterruptibleTask<? extends T, ? extends X>> tasks) throws X, InterruptedException {
        checkpoint();
        checkStop();
        var count = tasks.size();
        var results = new Object[count];
        Band<Exception> body = index -> results[index] = tasks.get(index).call();
        if (count <= 1 || HELPERS == 0) {
            ParallelBands.<X>rethrowInterruptibly(runInline(count, body, true), null);
        } else {
            var batch = new Batch(count, body, TASKS, true);
            ParallelBands.<X>rethrowInterruptibly(execute(batch), batch.stop);
        }
        return (List<T>) Collections.unmodifiableList(Arrays.asList(results));
    }

    /**
     * Starts a computation that a helper may run while the calling thread does other work; the
     * caller then waits for its result with {@link Pending#join()}, or gives it up with
     * {@link Pending#cancel()}.
     *
     * <p>The computation runs at most once: on a helper if one picks it up first, otherwise on the
     * waiting thread inside {@link Pending#join()}, so waiting never depends on the helpers being
     * free; the submitting thread may also run it while it waits for other work of the module.
     * Without helper threads it always runs inside {@link Pending#join()}. Threads claim the
     * computations one thread starts in the order it started them, so a computation may wait for
     * the progress of computations the same thread started before it, provided that thread joins
     * them in the order it started them; started computations must not wait for one another in
     * any other way.
     *
     * @param task the computation
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw
     * @return the handle to wait for the result with
     */
    public static <T, X extends Exception> Pending<T, X> submit(Task<? extends T, ? extends X> task) {
        checkpoint();
        return post(new Pending<T, X>(task, false));
    }

    /**
     * Starts a computation without a result, as {@link #submit(Task)} does.
     *
     * @param body the computation
     * @param <X> the checked exception the computation may throw
     * @return the handle to wait for the computation with
     */
    public static <X extends Exception> Pending<Void, X> start(Action<? extends X> body) {
        return submit(() -> {
            body.run();
            return null;
        });
    }

    /**
     * Starts a computation that stops when its call is interrupted or it is canceled, as {@link #submit(Task)}
     * does.
     *
     * <p>The computation stops at the next unit at which it calls {@link #checkStop()} once its stop, or the stop
     * of the work the calling thread runs, is requested: by an interrupt of the thread that waits for it in
     * {@link InterruptiblePending#join()}, by an interrupt of the calling thread seen by the work it runs, or by
     * {@link InterruptiblePending#cancel()}.
     *
     * @param task the computation
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @return the handle to wait for the result with
     */
    public static <T, X extends Exception> InterruptiblePending<T, X> submitInterruptibly(
            InterruptibleTask<? extends T, ? extends X> task) {
        checkpoint();
        Task<T, Exception> body = task::call;
        return new InterruptiblePending<>(post(new Pending<T, Exception>(body, true)));
    }

    /**
     * Starts a computation without a result that stops when its call is interrupted or it is canceled, as
     * {@link #submitInterruptibly(InterruptibleTask)} does.
     *
     * @param body the computation
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @return the handle to wait for the computation with
     */
    public static <X extends Exception> InterruptiblePending<Void, X> startInterruptibly(
            InterruptibleAction<? extends X> body) {
        return submitInterruptibly(() -> {
            body.run();
            return null;
        });
    }

    /**
     * Starts a computation without a result that reads an input of any kind and stops when its call is
     * interrupted or it is canceled, as {@link #submitInterruptibly(InterruptibleTask)} does; its failures are
     * rethrown by {@link InputPending#join()}.
     *
     * @param body the computation
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait for the input
     * @return the handle to wait for the computation with
     */
    public static <X extends Exception, Y extends Exception> InputPending<X, Y> startInput(InputAction<X, Y> body) {
        checkpoint();
        return new InputPending<>(post(new Pending<Void, Exception>(() -> {
            body.run();
            return null;
        }, true)));
    }

    /**
     * Runs a computation on the calling thread outside any interruptible work and returns its failure instead of
     * throwing it, for work shared by several calls that must never stop halfway, such as a task of the frames a
     * decoder keeps in flight across its calls.
     *
     * <p>The computation does not see the stop of the work the calling thread runs: {@link #stopRequested()} is
     * {@code false} inside it, and a wait of it keeps an interrupt in the status ({@link #stopOnInterrupt()}
     * returns {@code false}). The caller observes the interrupt between such computations.
     *
     * @param body the computation
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @return what the computation threw, or {@code null} if it completed
     */
    public static <X extends Exception> Throwable capture(InterruptibleAction<X> body) {
        var local = LOCAL.get();
        var outer = local.stop;
        local.stop = null;
        try {
            return runInline(1, index -> body.run(), false);
        } finally {
            local.stop = outer;
        }
    }

    /**
     * The part of a call that no interrupt ends, entered and left without allocating, for a body that throws several
     * checked exceptions or runs on every packet: what {@link #shielded} does around a lambda, {@link #enter()} and
     * {@link #exit()} do around the code between them. One object serves its owner's calls, one at a time.
     */
    public static final class Shield {
        /**
         * The scope state of the thread before {@link #enter()}, or {@code null} outside.
         */
        private Local local;

        /**
         * The stop the work around the shielded part sees, put back by {@link #exit()}.
         */
        private Stop outerStop;

        /**
         * Whether the thread ran another call's work before {@link #enter()}.
         */
        private boolean outerForeign;

        /**
         * Enters the shielded part: {@link #checkStop()} and the interruptible waits of the library no longer answer
         * the thread's interrupt status nor the stop of the work around, until {@link #exit()}.
         *
         * <p>The shield must not be entered already.
         */
        public void enter() {
            if (local != null) {
                throw new AssertionError("the shield is entered already");
            }
            var current = LOCAL.get();
            local = current;
            outerStop = current.stop;
            outerForeign = current.foreign;
            current.stop = null;
            current.foreign = true;
        }

        /**
         * Leaves the shielded part, which does nothing outside it.
         */
        public void exit() {
            var current = local;
            if (current == null) {
                return;
            }
            current.stop = outerStop;
            current.foreign = outerForeign;
            local = null;
            outerStop = null;
        }
    }

    /**
     * Runs a computation on the calling thread that no interrupt ends, though it calls {@link #checkStop()} and
     * waits interruptibly for callers that can stop: inside it the thread's interrupt status is left alone and no
     * stop of the work around it is seen, as on a helper that runs another call's work. See
     * {@link Uninterruptible#call}.
     *
     * @param body the computation
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @return the result of the computation
     * @throws X if the computation fails with it
     * @throws InterruptedException if the computation throws one, which its checks and waits never do here
     */
    static <T, X extends Exception> T shielded(InterruptibleTask<? extends T, ? extends X> body)
            throws X, InterruptedException {
        var local = LOCAL.get();
        var outerStop = local.stop;
        var outerForeign = local.foreign;
        local.stop = null;
        local.foreign = true;
        try {
            return body.call();
        } finally {
            local.stop = outerStop;
            local.foreign = outerForeign;
        }
    }

    /**
     * Runs a computation without a result as {@link #shielded} does, for a computation that throws several checked
     * exceptions. See {@link Uninterruptible#runAll}.
     *
     * @param body the computation
     * @param <A> a checked exception the computation throws
     * @param <B> a checked exception the computation throws
     * @param <C> a checked exception the computation throws
     * @param <D> a checked exception the computation throws
     * @throws A if the computation fails with it
     * @throws B if the computation fails with it
     * @throws C if the computation fails with it
     * @throws D if the computation fails with it
     * @throws InterruptedException if the computation throws one, which its checks and waits never do here
     */
    static <A extends Exception, B extends Exception, C extends Exception, D extends Exception> void shieldedAll(
            Uninterruptible.Work<? extends A, ? extends B, ? extends C, ? extends D> body)
            throws A, B, C, D, InterruptedException {
        var local = LOCAL.get();
        var outerStop = local.stop;
        var outerForeign = local.foreign;
        local.stop = null;
        local.foreign = true;
        try {
            body.run();
        } finally {
            local.stop = outerStop;
            local.foreign = outerForeign;
        }
    }

    /**
     * Starts a computation without a result outside any interruptible work, as {@link #start(Action)} does, for
     * work shared by several calls that outlives the call that starts it, such as the worker loop of the frames a
     * decoder keeps in flight across its calls.
     *
     * <p>The computation does not see the stop of the work the starting thread runs, as {@link #capture} describes;
     * its owner stops it by its own means and waits for it with {@link Pending#cancel()} or {@link Pending#join()}.
     *
     * @param body the computation
     * @param <X> the checked exception the computation may throw
     * @return the handle to wait for the computation with
     */
    public static <X extends Exception> Pending<Void, X> startDetached(Action<? extends X> body) {
        checkpoint();
        return post(new Pending<Void, X>(() -> {
            body.run();
            return null;
        }, false, true));
    }

    /**
     * Runs a computation on the calling thread as interruptible work of its own, and returns its failure instead
     * of throwing it, as {@link InterruptiblePending#awaitFailure()} reports it, for code that must act on any
     * failure (abort a wavefront, join its helpers) before it reports one.
     *
     * <p>The interruptible work the computation starts ({@link #startInterruptibly}, {@link #runInterruptibly},
     * ...) is nested in it, so an interrupt of the calling thread seen by {@link #checkStop()} or by a wait of the
     * computation ({@link #stopOnInterrupt()}) stops that work too, even when the call runs outside any other
     * interruptible work. Once the stop was requested, the computation's failure is reported as
     * {@link InterruptiblePending#awaitFailure()} describes: an {@link InterruptedException}, the checked failure
     * suppressed in it, or an unchecked failure with one suppressed in it.
     *
     * @param body the computation
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     * @return what the computation threw, as described, an {@link InterruptedException} if its stop was requested
     * and it completed, or {@code null} if it completed
     */
    public static <X extends Exception> Throwable captureInterruptibly(InterruptibleAction<X> body) {
        Band<Exception> band = _ -> body.run();
        return captureInterruptibly(band);
    }

    /**
     * Runs a band, of index 0, as {@link #captureInterruptibly(InterruptibleAction)} runs a computation; it allocates
     * only the stop request.
     *
     * @param band runs with index 0
     * @return what the band threw, as described there, or {@code null}
     */
    static Throwable captureInterruptibly(Band<?> band) {
        var local = LOCAL.get();
        var outer = local.stop;
        var stop = new Stop(outer);
        local.stop = stop;
        Throwable failure;
        try {
            failure = attempt(band, 0);
        } finally {
            local.stop = outer;
        }
        return stopped(failure, stop);
    }

    /**
     * Starts a computation as {@link #submitInterruptibly(InterruptibleTask)} does, except that it shares the stop
     * request of the interruptible work the calling thread runs instead of having one nested in it.
     *
     * @param task the computation, which is never asked to stop alone
     * @param <T> the result type
     * @return the handle to wait for the computation with
     */
    static <T> Pending<T, Exception> startSharing(Task<T, Exception> task) {
        checkpoint();
        return post(new Pending<>(task, LOCAL.get().stop));
    }

    /**
     * Returns the failure of interruptible work to report once its wait is over: once the stop of the work was
     * requested, an {@link InterruptedException} (the work's own, or a new one in which the checked failure of
     * the work is suppressed) or an unchecked failure, a bug, with a new {@link InterruptedException} suppressed
     * in it so that its report sets the interrupt status again; otherwise the failure as it is.
     *
     * @param failure what the work threw, or {@code null}
     * @param stop the stop request of the work
     * @return the failure to report, or {@code null}
     */
    private static Throwable stopped(Throwable failure, Stop stop) {
        if (!stop.requested()) {
            return failure;
        }
        switch (failure) {
            case InterruptedException interrupted -> {
                return interrupted;
            }
            case RuntimeException exception -> {
                exception.addSuppressed(new InterruptedException("the computation was stopped"));
                return exception;
            }
            case Error error -> {
                error.addSuppressed(new InterruptedException("the computation was stopped"));
                return error;
            }
            case null -> {
                return new InterruptedException("the computation was stopped");
            }
            default -> {
                var interrupted = new InterruptedException("the computation was stopped");
                interrupted.addSuppressed(failure);
                return interrupted;
            }
        }
    }

    /**
     * Posts a started computation on the board, when there are helpers to claim it.
     *
     * @param pending the computation
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw
     * @return {@code pending}
     */
    private static <T, X extends Exception> Pending<T, X> post(Pending<T, X> pending) {
        if (HELPERS > 0) {
            pending.posted = true;
            BOARD.offer(pending);
            POSTED.incrementAndGet();
            signal(1);
        }
        return pending;
    }

    /**
     * Runs every task of a batch on the calling thread in index order.
     *
     * @param count the number of tasks
     * @param body the computation of one task
     * @param interruptible whether the tasks stop when their call is interrupted: the tasks after one that threw
     * {@link InterruptedException} do not run
     * @return the failure of the first failing task, with the others suppressed in it, or {@code null}
     */
    private static Throwable runInline(int count, Band<?> body, boolean interruptible) {
        Failure failures = null;
        for (var index = 0; index < count; index++) {
            var failure = attempt(body, index);
            if (failure != null) {
                failures = new Failure(index, failure, failures);
                if (interruptible && failure instanceof InterruptedException) {
                    break;
                }
            }
        }
        return Failure.first(failures);
    }

    /**
     * Runs a band on the calling thread and returns its failure instead of throwing it.
     *
     * @param band the computation
     * @param index its index
     * @return what the band threw, or {@code null} if it completed
     */
    static Throwable attempt(Band<?> band, int index) {
        try {
            band.run(index);
            return null;
        } catch (Throwable throwable) {
            return throwable;
        }
    }

    /**
     * Posts a batch, takes part in it until every task is claimed, and waits for the tasks other
     * threads claimed.
     *
     * @param batch the batch, created by the calling thread
     * @return the failure of the first failing task, with the others suppressed in it, or {@code null}
     */
    private static Throwable execute(Batch batch) {
        var pipeline = batch.kind == STAGES;
        if (pipeline) {
            batch.next = 1;
        }
        BOARD.offer(batch);
        POSTED.incrementAndGet();
        signal(batch.count - 1);
        if (pipeline) {
            batch.runStages();
        } else {
            batch.runAll();
        }
        BOARD.remove(batch);
        batch.await();
        return Failure.first(batch.failures);
    }

    /**
     * Rethrows the failure of a computation whose checked exceptions are {@code X}: an unchecked exception or an
     * error as itself, any other failure as {@code X}.
     *
     * @param failure the failure, or {@code null} for none
     * @param <X> the checked exception the computation may throw
     * @throws X if {@code failure} is a checked exception
     * @throws RuntimeException if {@code failure} is one
     * @throws Error if {@code failure} is one
     */
    @SuppressWarnings("unchecked")
    private static <X extends Exception> void rethrow(Throwable failure) throws X {
        switch (failure) {
            case null -> {
            }
            case RuntimeException exception -> throw exception;
            case Error error -> throw error;
            // Sound: the computation's functional interface declares only X among the checked exceptions.
            default -> throw (X) failure;
        }
    }

    /**
     * Rethrows the failure of interruptible work whose checked exceptions are {@code X} and
     * {@link InterruptedException}, or reports its stop.
     *
     * <p>Once the stop of the work was requested, the work reports {@link InterruptedException} whatever its tasks
     * did: a task's own, or a new one in which the checked failure of the first failing task is suppressed; an
     * unchecked failure is rethrown as itself, with the interrupt status of the calling thread set again, since
     * the request consumed it.
     *
     * @param failure the failure, or {@code null} for none
     * @param stop the stop request of the work, or {@code null} for work that ran on the calling thread alone,
     * whose stop is the {@link InterruptedException} of a task
     * @param <X> the checked exception the work may throw
     * @throws X if {@code failure} is a checked exception other than {@link InterruptedException}
     * @throws RuntimeException if {@code failure} is one
     * @throws Error if {@code failure} is one
     * @throws InterruptedException if the stop of the work was requested, or {@code failure} is one
     */
    private static <X extends Exception> void rethrowInterruptibly(Throwable failure, Stop stop)
            throws X, InterruptedException {
        if (stop != null && stop.requested()) {
            switch (failure) {
                case InterruptedException interrupted -> throw interrupted;
                case RuntimeException exception -> {
                    Uninterruptible.restore(true);
                    throw exception;
                }
                case Error error -> {
                    Uninterruptible.restore(true);
                    throw error;
                }
                case null -> throw new InterruptedException("the computation was stopped");
                default -> {
                    var stopped = new InterruptedException("the computation was stopped");
                    stopped.addSuppressed(failure);
                    throw stopped;
                }
            }
        }
        if (failure instanceof InterruptedException interrupted) {
            throw interrupted;
        }
        ParallelBands.<X>rethrow(failure);
    }

    /**
     * Rethrows the failure of interruptible work that reads an input whose exceptions are {@code X}, as
     * {@link #rethrowInterruptibly(Throwable, Stop)} does, a media exception as itself.
     *
     * @param failure the failure, or {@code null} for none
     * @param stop the stop request of the work, or {@code null} for work that ran on the calling thread alone
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait for the input
     * @throws X if {@code failure} is a checked exception other than a media exception or an
     * {@link InterruptedException}
     * @throws MediaException if {@code failure} is one
     * @throws Y if {@code failure} is one
     * @throws InterruptedException if the stop of the work was requested, or {@code failure} is one
     */
    private static <X extends Exception, Y extends Exception> void rethrowInput(Throwable failure, Stop stop)
            throws X, MediaException, Y, InterruptedException {
        if (failure instanceof MediaException media && (stop == null || !stop.requested())) {
            throw media;
        }
        // Sound: the computation's InputAction or InputBand declares only X, MediaException, Y and
        // InterruptedException among the checked exceptions, and this method declares all four, so a failure that is
        // a Y thrown as X is still declared.
        ParallelBands.<X>rethrowInterruptibly(failure, stop);
    }

    /**
     * Waits a little for a condition another thread will make true: runs one piece of work the
     * waiting thread may help with, or else spins until {@link #SPIN_NANOS} after {@code since}
     * ({@link #YOUNG_SPIN_NANOS} for a young operation waiting for its own batch), or else parks
     * until unparked.
     *
     * <p>The caller re-checks its condition after every call; whoever makes it true unparks the
     * waiting thread. An interrupt ends the park early and stays set.
     *
     * @param blocker the object the thread parks on
     * @param since the {@link System#nanoTime()} at which the wait began
     * @param before the sequence number of the work waited for: the thread runs only its own
     * started computations posted before it
     * @param waited the stop request of the interruptible work waited for, or {@code null}
     * @param batch whether the thread waits for the tasks or stages of its own batch, which the
     * helpers run for it, rather than for a started computation, which may be long
     */
    private static void pause(Object blocker, long since, long before, Stop waited, boolean batch) {
        var local = LOCAL.get();
        if (help(local, before, waited, batch)) {
            return;
        }
        var now = System.nanoTime();
        if (now - since < (batch && local.young(now) ? YOUNG_SPIN_NANOS : SPIN_NANOS)) {
            Thread.onSpinWait();
            return;
        }
        local.pauseAt(now);
        var compensated = !local.helper && !Thread.currentThread().isVirtual();
        if (compensated && PARKED.getAndIncrement() == 0 && !BOARD.isEmpty()) {
            signal(1);
        }
        LockSupport.park(blocker);
        if (compensated) {
            PARKED.decrementAndGet();
        }
        local.resumeAt(System.nanoTime());
    }

    /**
     * Returns the most helpers that may run tasks at once: {@link #HELPERS}, plus one while a
     * platform thread other than a helper is parked in a wait of this class, plus one for every
     * helper blocked in a wait declared with {@link #beginBlocking()}, at most {@link #HELPERS}
     * more.
     *
     * @return the limit, at most twice {@link #THREADS} minus one
     */
    private static int limit() {
        return HELPERS + (PARKED.get() > 0 ? 1 : 0) + Math.min(BLOCKED.get(), HELPERS);
    }

    /**
     * Declares that the calling thread is about to block until another computation of the module
     * makes progress, such as a picture waiting for the rows of its reference picture; the thread
     * calls {@link #endBlocking()} once it runs again.
     *
     * <p>A helper that blocks keeps no processor busy, so while it is blocked one more helper may
     * claim posted work, up to {@link #HELPERS} more in all: the work the blocked tasks wait for,
     * and the work other operations posted, keeps running. On other threads this does nothing.
     */
    public static void beginBlocking() {
        if (HELPERS > 0 && LOCAL.get().helper) {
            BLOCKED.incrementAndGet();
            if (!BOARD.isEmpty()) {
                signal(1);
            }
        }
    }

    /**
     * Ends a wait declared with {@link #beginBlocking()}.
     */
    public static void endBlocking() {
        if (HELPERS > 0 && LOCAL.get().helper) {
            BLOCKED.decrementAndGet();
        }
    }

    /**
     * Runs one piece of posted work that a waiting thread may take on and no helper has claimed: a
     * band of the same call, or a computation the calling thread started before the work it waits
     * for.
     *
     * <p>The call is the outermost interruptible work around the wait. A band of it may have been
     * posted by a helper, inside a task that helper runs: it is still work of the call, so the
     * interrupt of the thread that made the call stops it. The bands of other calls are left to
     * their callers and the helpers, because the thread could answer its own interrupt only once
     * such a band, which may be long, has ended. Outside interruptible work a wait answers no
     * interrupt, and the thread runs any band posted outside interruptible work too.
     *
     * <p>The work waited for may itself wait for the computations the thread started before it, such
     * as the picture whose rows it refers to, so the thread runs those even when they belong to no
     * call or to another one, with its interrupt kept for the wait. A thread waiting for its own
     * batch leaves the interruptible computations of earlier calls, whose progress no band waits for.
     *
     * <p>Computations of {@link #invokeAll} and pipeline stages are left to their callers and the
     * helpers: the former can be long, the latter may wait. Computations the thread started after
     * the work it waits for are left too: they may be long, and may even wait for that work.
     *
     * <p>A thread that found nothing to help with does not look at the board again, for the same
     * wait, until more work is posted: the look walks the board with an iterator, which a thread
     * spinning in {@link #pause} would otherwise allocate on every turn.
     *
     * @param local the state of the calling thread
     * @param before the sequence number of the work the thread waits for
     * @param waited the stop request of the interruptible work waited for, or {@code null}
     * @param batch whether the thread waits for its own batch rather than for a started computation
     * @return {@code true} when a piece of work was run
     */
    private static boolean help(Local local, long before, Stop waited, boolean batch) {
        if (BOARD.isEmpty()) {
            return false;
        }
        if (local.helpDepth >= MAX_HELP_DEPTH) {
            return false;
        }
        var posts = POSTED.get();
        if (posts == local.idlePosted && before == local.idleBefore) {
            return false;
        }
        var self = Thread.currentThread();
        var call = Stop.root(waited != null ? waited : local.stop);
        local.helpDepth++;
        try {
            for (var work : BOARD) {
                switch (work) {
                    case Batch posted -> {
                        if (posted.kind == BANDS && posted.call() == call && posted.runOne(call != null)) {
                            return true;
                        }
                    }
                    case Pending<?, ?> pending -> {
                        if (pending.owner != self || pending.sequence >= before) {
                            continue;
                        }
                        var same = pending.call() == call;
                        if ((same || !batch || pending.stop == null) && pending.runOne(same)) {
                            BOARD.remove(pending);
                            return true;
                        }
                    }
                }
            }
            local.idlePosted = posts;
            local.idleBefore = before;
            return false;
        } finally {
            local.helpDepth--;
        }
    }

    /**
     * Wakes sleeping helpers, starting new ones while fewer than the maximum are alive, to claim
     * newly posted work.
     *
     * <p>The work is posted before this is called, and a helper going to sleep registers itself
     * before it looks at the board one last time, so either the helper sees the work or this sees
     * the helper. At most {@link #WAKE_FANOUT} helpers are woken directly; a woken helper that
     * finds more unclaimed tasks than it can take wakes {@link #WAKE_FANOUT} more, so the sleeping
     * helpers wake as a tree and the poster, which waits for each unpark, starts its own share of
     * the work after two. Helpers that cannot be woken because too few exist are started here
     * instead. A helper that cannot be started is ignored: the caller runs the work itself.
     *
     * @param wanted the number of helpers the work can use
     */
    private static void signal(int wanted) {
        var limit = limit();
        if (idleCount == 0 && started >= limit) {
            return;
        }
        var remaining = Math.min(wanted, limit);
        remaining -= wake(Math.min(remaining, WAKE_FANOUT));
        remaining -= idleCount;
        if (remaining <= 0) {
            return;
        }
        var start = 0;
        var first = 0;
        synchronized (LOCK) {
            start = Math.min(remaining, limit - started);
            if (start > 0) {
                started += start;
                first = created;
                created += start;
            }
        }
        for (var i = 0; i < start; i++) {
            try {
                new Helper(first + i + 1).thread.start();
            } catch (Throwable failure) {
                synchronized (LOCK) {
                    started--;
                }
            }
        }
    }

    /**
     * Wakes up to {@code max} sleeping helpers, taking them off {@link #IDLE} under the lock and
     * unparking them after it is released, since an unpark can take tens of microseconds.
     *
     * @param max the most helpers to wake, at most {@link #WAKE_FANOUT}
     * @return the number of helpers woken
     */
    private static int wake(int max) {
        Helper first = null;
        Helper second = null;
        var woke = 0;
        synchronized (LOCK) {
            Helper helper;
            while (woke < max && (helper = IDLE.pollFirst()) != null) {
                helper.woken = true;
                if (woke == 0) {
                    first = helper;
                } else {
                    second = helper;
                }
                woke++;
            }
            if (woke > 0) {
                idleCount = IDLE.size();
            }
        }
        if (first != null) {
            LockSupport.unpark(first.thread);
        }
        if (second != null) {
            LockSupport.unpark(second.thread);
        }
        return woke;
    }

    /**
     * Work posted on the board: a batch of tasks or one started computation.
     */
    private sealed interface Work permits Batch, Pending {
        /**
         * Claims and runs one unclaimed task.
         *
         * @param own whether the calling thread runs the task as a part of the call it makes, so that its interrupt
         * stops the task, as far as it concerns the work the thread already runs; a helper makes no call
         * @return {@code false} when no task was left to claim
         */
        boolean runOne(boolean own);

        /**
         * Returns how many tasks no thread has claimed yet, at least as an estimate.
         *
         * @return the number of unclaimed tasks
         */
        int unclaimed();
    }

    /**
     * A helper thread: it claims posted work until the board is empty, then sleeps until woken or
     * until it has been idle for {@link #IDLE_NANOS}.
     */
    private static final class Helper implements Runnable {
        /**
         * The thread running this helper.
         */
        private final Thread thread;

        /**
         * Whether a poster has taken this helper off {@link #IDLE} to claim new work.
         */
        private volatile boolean woken;

        /**
         * Creates a helper and its unstarted daemon thread.
         *
         * @param number the number in the thread name
         */
        Helper(int number) {
            this.thread = Thread.ofPlatform()
                    .name("smalt-worker-" + number)
                    .daemon(true)
                    .inheritInheritableThreadLocals(false)
                    .unstarted(this);
            thread.setContextClassLoader(ParallelBands.class.getClassLoader());
        }

        /**
         * Claims work until the helper has been idle for {@link #IDLE_NANOS}.
         */
        @Override
        public void run() {
            LOCAL.get().helper = true;
            var exited = false;
            try {
                do {
                    drain();
                } while (sleep());
                exited = true;
            } finally {
                if (!exited) {
                    synchronized (LOCK) {
                        IDLE.remove(this);
                        idleCount = IDLE.size();
                        started--;
                    }
                }
            }
        }

        /**
         * Claims and runs the tasks of the oldest posted work until the board is empty, removing
         * the work whose tasks are all claimed, or until {@link #limit()} helpers are busy.
         */
        private static void drain() {
            Work work;
            while ((work = BOARD.peek()) != null && BUSY.get() < limit()) {
                BUSY.incrementAndGet();
                boolean ran;
                try {
                    ran = work.runOne(false);
                } finally {
                    BUSY.decrementAndGet();
                }
                if (!ran) {
                    BOARD.remove(work);
                }
            }
        }

        /**
         * Sleeps until woken for new work.
         *
         * @return {@code true} to claim work again, {@code false} when the helper has stopped
         * after being idle for {@link #IDLE_NANOS}
         */
        private boolean sleep() {
            synchronized (LOCK) {
                woken = false;
                IDLE.addFirst(this);
                idleCount = IDLE.size();
            }
            if (BOARD.peek() != null && BUSY.get() < limit()) {
                synchronized (LOCK) {
                    if (!woken && IDLE.remove(this)) {
                        idleCount = IDLE.size();
                    }
                }
                return true;
            }
            var deadline = System.nanoTime() + IDLE_NANOS;
            while (!woken) {
                var left = deadline - System.nanoTime();
                if (left <= 0) {
                    synchronized (LOCK) {
                        if (!woken) {
                            IDLE.remove(this);
                            idleCount = IDLE.size();
                            if (BOARD.peek() != null) {
                                return true;
                            }
                            started--;
                            return false;
                        }
                    }
                    break;
                }
                LockSupport.parkNanos(this, left);
                Thread.interrupted();
            }
            var work = BOARD.peek();
            if (work != null && idleCount != 0 && work.unclaimed() > 1) {
                wake(WAKE_FANOUT);
            }
            return true;
        }
    }

    /**
     * The shared state of a batch of tasks: the next unclaimed index, the number of unfinished
     * tasks, the finished stages of a pipeline and the failures.
     */
    private static final class Batch implements Work {
        /**
         * The handle of {@link #next}.
         */
        private static final VarHandle NEXT;

        /**
         * The handle of {@link #remaining}.
         */
        private static final VarHandle REMAINING;

        /**
         * The handle of {@link #finished}.
         */
        private static final VarHandle FINISHED;

        /**
         * The handle of {@link #failures}.
         */
        private static final VarHandle FAILURES;

        static {
            try {
                var lookup = MethodHandles.lookup();
                NEXT = lookup.findVarHandle(Batch.class, "next", int.class);
                REMAINING = lookup.findVarHandle(Batch.class, "remaining", int.class);
                FINISHED = lookup.findVarHandle(Batch.class, "finished", int.class);
                FAILURES = lookup.findVarHandle(Batch.class, "failures", Failure.class);
            } catch (ReflectiveOperationException exception) {
                throw new ExceptionInInitializerError(exception);
            }
        }

        /**
         * The number of tasks.
         */
        private final int count;

        /**
         * The computation of one task.
         */
        private final Band<?> body;

        /**
         * The kind of batch: {@link #BANDS}, {@link #TASKS} or {@link #STAGES}.
         */
        private final int kind;

        /**
         * The thread that posted the batch, woken when the last task completes, and for a
         * pipeline when any stage completes.
         */
        private final Thread caller;

        /**
         * The sequence number of the batch among all posted work.
         */
        private final long sequence;

        /**
         * The stop request of the work the posting thread ran, under which plain tasks run, or {@code null}.
         */
        private final Stop context;

        /**
         * The stop request of the batch, under which its tasks run, or {@code null} for a plain batch.
         */
        private final Stop stop;

        /**
         * The index of the next task to claim.
         */
        private volatile int next;

        /**
         * The number of tasks that have not completed.
         */
        private volatile int remaining;

        /**
         * The completed stages of a pipeline, one bit per stage.
         */
        private volatile int finished;

        /**
         * The failures recorded so far, the latest first, or {@code null}.
         */
        private volatile Failure failures;

        /**
         * Creates the state of a batch posted by the calling thread.
         *
         * @param count the number of tasks
         * @param body the computation of one task
         * @param kind the kind of batch
         * @param interruptible whether the tasks stop when their call is interrupted
         */
        Batch(int count, Band<?> body, int kind, boolean interruptible) {
            this.count = count;
            this.body = body;
            this.kind = kind;
            this.caller = Thread.currentThread();
            this.remaining = count;
            this.sequence = SEQUENCE.incrementAndGet();
            this.context = LOCAL.get().stop;
            this.stop = interruptible ? new Stop(context) : null;
        }

        @Override
        public int unclaimed() {
            return Math.max(0, count - next);
        }

        /**
         * Returns the call the tasks belong to.
         *
         * @return the stop request of the outermost interruptible work around them, or {@code null} outside any
         */
        Stop call() {
            return Stop.root(stop != null ? stop : context);
        }

        @Override
        public boolean runOne(boolean own) {
            if (next >= count) {
                return false;
            }
            var index = (int) NEXT.getAndAdd(this, 1);
            if (index >= count) {
                return false;
            }
            runTask(index, own);
            return true;
        }

        /**
         * Runs a claimed task, records its failure, and wakes the caller when the batch or, for
         * a pipeline, a stage completes.
         *
         * @param index the index of the task
         * @param own whether the thread runs it as a part of the call it makes
         */
        private void runTask(int index, boolean own) {
            var local = LOCAL.get();
            var outerStop = local.stop;
            var outerForeign = local.foreign;
            local.stop = stop != null ? stop : context;
            local.foreign = outerForeign || !own;
            try {
                body.run(index);
            } catch (Throwable throwable) {
                fail(index, throwable);
            } finally {
                local.stop = outerStop;
                local.foreign = outerForeign;
                if (kind == STAGES) {
                    FINISHED.getAndBitwiseOr(this, 1 << index);
                }
                var last = (int) REMAINING.getAndAdd(this, -1) == 1;
                if ((last || kind == STAGES) && Thread.currentThread() != caller) {
                    LockSupport.unpark(caller);
                }
            }
        }

        /**
         * Claims and runs tasks until none are left to claim.
         */
        void runAll() {
            boolean claimed;
            do {
                claimed = runOne(true);
            } while (claimed);
        }

        /**
         * Runs the stages of a pipeline on its caller: the first stage, which the caller claimed
         * before posting the batch, then every later stage no helper has claimed, each only once
         * the stages before it have finished.
         */
        void runStages() {
            runTask(0, true);
            var since = 0L;
            var interrupted = false;
            heedSignal(LOCAL.get(), stop);
            while (true) {
                var stage = next;
                if (stage >= count) {
                    break;
                }
                var before = (1 << stage) - 1;
                if ((finished & before) == before) {
                    if (NEXT.compareAndSet(this, stage, stage + 1)) {
                        runTask(stage, true);
                    }
                    since = 0L;
                    continue;
                }
                if (since == 0L) {
                    since = System.nanoTime();
                }
                pause(this, since, sequence, stop, true);
                interrupted |= keepsInterrupt(stop);
            }
            Uninterruptible.restore(interrupted);
        }

        /**
         * Records the failure of a task.
         *
         * @param index the index of the task
         * @param failure what the task threw
         */
        void fail(int index, Throwable failure) {
            Failure head;
            do {
                head = failures;
            } while (!FAILURES.compareAndSet(this, head, new Failure(index, failure, head)));
        }

        /**
         * Waits until every task has completed, helping with other work meanwhile.
         */
        void await() {
            if (remaining == 0) {
                return;
            }
            var since = System.nanoTime();
            var interrupted = false;
            heedSignal(LOCAL.get(), stop);
            while (remaining != 0) {
                pause(this, since, sequence, stop, true);
                interrupted |= keepsInterrupt(stop);
            }
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * A recorded failure of a task, in a list of failures.
     *
     * @param index the index of the task
     * @param failure what the task threw
     * @param next the failure recorded before, or {@code null}
     */
    private record Failure(int index, Throwable failure, Failure next) {
        /**
         * Returns the failure of the lowest task index in a list, with the distinct failures of
         * the other tasks, in index order, suppressed in it.
         *
         * @param head the latest recorded failure, or {@code null}
         * @return the first failure, or {@code null} for an empty list
         */
        static Throwable first(Failure head) {
            if (head == null) {
                return null;
            }
            var size = 0;
            for (var node = head; node != null; node = node.next()) {
                size++;
            }
            var sorted = new Failure[size];
            var i = 0;
            for (var node = head; node != null; node = node.next()) {
                sorted[i++] = node;
            }
            Arrays.sort(sorted, (a, b) -> Integer.compare(a.index(), b.index()));
            var first = sorted[0].failure();
            for (var k = 1; k < size; k++) {
                var other = sorted[k].failure();
                var seen = false;
                for (var j = 0; j < k && !seen; j++) {
                    seen = sorted[j].failure() == other;
                }
                if (!seen) {
                    first.addSuppressed(other);
                }
            }
            return first;
        }
    }

    /**
     * A computation started by {@link #submit(Task)} or {@link #start(Action)}, which runs at
     * most once.
     *
     * <p>Any thread may wait for the computation, and several may wait one after the other; the
     * result and the failure are reported to each.
     *
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw
     */
    public static final class Pending<T, X extends Exception> implements Work {
        /**
         * The state of a computation no thread has claimed yet.
         */
        private static final int QUEUED = 0;

        /**
         * The state of a computation a thread is running.
         */
        private static final int RUNNING = 1;

        /**
         * The state of a finished computation.
         */
        private static final int DONE = 2;

        /**
         * The state of a computation canceled before any thread started it.
         */
        private static final int CANCELED = 3;

        /**
         * The handle of {@link #state}.
         */
        private static final VarHandle STATE;

        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Pending.class, "state", int.class);
            } catch (ReflectiveOperationException exception) {
                throw new ExceptionInInitializerError(exception);
            }
        }

        /**
         * The thread that started the computation, which may run it while waiting for other work.
         */
        private final Thread owner;

        /**
         * The sequence number of the computation among all posted work.
         */
        private final long sequence;

        /**
         * The stop request of the work the starting thread ran, under which a plain computation runs, or
         * {@code null}.
         */
        private final Stop context;

        /**
         * The stop request of the computation, under which it runs, or {@code null} for a plain computation.
         */
        private final Stop stop;

        /**
         * The computation, released once claimed so that a finished handle does not keep its
         * inputs reachable.
         */
        private Task<? extends T, ?> task;

        /**
         * Whether the handle was posted on the board.
         */
        private boolean posted;

        /**
         * The state: {@link #QUEUED}, {@link #RUNNING}, {@link #DONE} or {@link #CANCELED}.
         */
        private volatile int state;

        /**
         * The thread waiting for the computation, or {@code null} while none is.
         */
        private volatile Thread waiter;

        /**
         * The result, once computed.
         */
        private T result;

        /**
         * The failure of the computation, or {@code null}.
         */
        private Throwable failure;

        /**
         * Creates the handle of a computation started by the calling thread.
         *
         * @param task the computation
         * @param interruptible whether the computation stops when its call is interrupted or it is canceled
         */
        private Pending(Task<? extends T, ?> task, boolean interruptible) {
            this(task, interruptible, false);
        }

        /**
         * Creates the handle of a computation started by the calling thread, possibly outside any interruptible
         * work.
         *
         * @param task the computation
         * @param interruptible whether the computation stops when its call is interrupted or it is canceled
         * @param detached whether the computation runs outside the interruptible work the calling thread runs
         */
        private Pending(Task<? extends T, ?> task, boolean interruptible, boolean detached) {
            this.task = task;
            this.owner = Thread.currentThread();
            this.sequence = SEQUENCE.incrementAndGet();
            this.context = detached ? null : LOCAL.get().stop;
            this.stop = interruptible ? new Stop(context) : null;
        }

        /**
         * Creates the handle of an interruptible computation started by the calling thread that shares the stop request
         * of the work around it.
         *
         * @param task the computation
         * @param stop the stop request
         */
        private Pending(Task<? extends T, ?> task, Stop stop) {
            this.task = task;
            this.owner = Thread.currentThread();
            this.sequence = SEQUENCE.incrementAndGet();
            this.context = null;
            this.stop = stop;
        }

        @Override
        public int unclaimed() {
            return 1;
        }

        /**
         * Returns the call the computation belongs to.
         *
         * @return the stop request of the outermost interruptible work around it, or {@code null} outside any
         */
        Stop call() {
            return Stop.root(stop != null ? stop : context);
        }

        @Override
        public boolean runOne(boolean own) {
            if (state != QUEUED || !STATE.compareAndSet(this, QUEUED, RUNNING)) {
                return false;
            }
            var body = task;
            task = null;
            var local = LOCAL.get();
            var outerStop = local.stop;
            var outerForeign = local.foreign;
            local.stop = stop != null ? stop : context;
            local.foreign = outerForeign || !own;
            try {
                result = body.call();
            } catch (Throwable throwable) {
                failure = throwable;
            } finally {
                local.stop = outerStop;
                local.foreign = outerForeign;
                state = DONE;
                var thread = waiter;
                if (thread != null && thread != Thread.currentThread()) {
                    LockSupport.unpark(thread);
                }
            }
            return true;
        }

        /**
         * Returns an array of handles, all {@code null}, for computations of one type.
         *
         * @param length the length of the array
         * @param <T> the result type
         * @param <X> the checked exception the computations may throw
         * @return the array
         */
        @SuppressWarnings("unchecked")
        public static <T, X extends Exception> Pending<T, X>[] array(int length) {
            return (Pending<T, X>[]) new Pending<?, ?>[length];
        }

        /**
         * Waits for the computation, running it on the calling thread if no helper has started it,
         * and returns its result.
         *
         * @return the result
         * @throws IllegalStateException if the computation was canceled
         * @throws X if the computation threw it
         * @throws RuntimeException if the computation threw one
         * @throws Error if the computation threw one
         */
        public T join() throws X {
            ParallelBands.<X>rethrow(finish());
            return result;
        }

        /**
         * Waits for the computation, running it on the calling thread if no helper has started it.
         *
         * @return the failure of the computation, or {@code null} if it succeeded
         * @throws IllegalStateException if the computation was canceled
         */
        private Throwable finish() {
            checkpoint();
            if (runOne(true) && posted) {
                BOARD.remove(this);
            }
            awaitDone(stop);
            if (failure == null && state == CANCELED) {
                throw new IllegalStateException("codec task canceled");
            }
            return failure;
        }

        /**
         * Waits for an interruptible computation and returns its failure, as
         * {@link InterruptiblePending#awaitFailure()} does.
         *
         * @return what the computation threw, or an {@link InterruptedException} once its stop was requested, or
         * {@code null}
         * @throws IllegalStateException if the computation was canceled
         */
        Throwable awaitFailure() {
            return stopped(finish(), stop);
        }

        /**
         * Returns whether a thread has started the computation, or it finished or was canceled.
         *
         * <p>The value is a snapshot: a computation reported as not started may start at once.
         *
         * @return {@code false} while the computation waits for a thread to claim it
         */
        public boolean started() {
            return state != QUEUED;
        }

        /**
         * Prevents the computation from running if no thread has started it, without waiting.
         *
         * @return {@code true} if the computation will never run, {@code false} if a thread
         * started it (it may still be running) or it already finished
         */
        public boolean tryCancel() {
            if (state == CANCELED) {
                return true;
            }
            if (!STATE.compareAndSet(this, QUEUED, CANCELED)) {
                return false;
            }
            task = null;
            if (posted) {
                BOARD.remove(this);
            }
            return true;
        }

        /**
         * Prevents the computation from running if no thread has started it, and otherwise waits
         * for it to finish, ignoring its failure; an interruptible computation is first asked to stop. This reports
         * no stop, so an interrupt of the wait stops the work the calling thread runs, if any, or stays set.
         */
        public void cancel() {
            if (stop != null) {
                stop.request();
            }
            if (STATE.compareAndSet(this, QUEUED, CANCELED)) {
                task = null;
                if (posted) {
                    BOARD.remove(this);
                }
                return;
            }
            awaitDone(null);
        }

        /**
         * Waits until a computation that a thread claimed has finished, helping with other work meanwhile, and gives
         * up the wait when the call of the waiting thread is interrupted; the computation goes on regardless.
         *
         * <p>For work that outlives the call waiting for it ({@link #startDetached}), such as a picture a decoder
         * keeps in flight across its calls: the call answers its interrupt at once and a later call waits again. The
         * interrupt is seen as {@link #checkStop()} sees it, except that the count armed by
         * {@link #interruptAt(int)} is left alone; a waiting thread that runs another call's work keeps its interrupt
         * status for its owner and waits on. This never runs the computation itself.
         *
         * @throws InterruptedException if the call of the waiting thread was interrupted, or the interruptible work
         * it runs was asked to stop; the interrupt status is then clear
         */
        public void awaitInterruptibly() throws InterruptedException {
            if (state >= DONE) {
                return;
            }
            var local = LOCAL.get();
            waiter = Thread.currentThread();
            var since = System.nanoTime();
            var kept = false;
            try {
                while (state < DONE) {
                    if (!local.foreign && local.signaled()) {
                        heedSignal(local, null);
                        throw new InterruptedException("the wait was stopped");
                    }
                    pause(this, since, sequence, null, false);
                    if (Thread.interrupted()) {
                        if (local.foreign) {
                            kept = true;
                        } else {
                            if (local.stop != null) {
                                local.stop.requestRoot();
                            }
                            throw new InterruptedException("the wait was interrupted");
                        }
                    }
                    if (local.stop != null && local.stop.requested() && state < DONE) {
                        throw new InterruptedException("the computation was stopped");
                    }
                }
            } finally {
                waiter = null;
                Uninterruptible.restore(kept);
            }
        }

        /**
         * Waits until the computation has finished or been canceled, helping with other work
         * meanwhile.
         *
         * <p>The waiting thread registers itself before it checks the state, and a finishing
         * computation sets the state before it looks for a waiter, so either the waiter sees the
         * computation finished or the computation wakes the waiter.
         *
         * @param waited the stop request of the computation when the caller reports its stop, which then consumes an
         * interrupt of the wait, otherwise {@code null}
         */
        private void awaitDone(Stop waited) {
            if (state >= DONE) {
                return;
            }
            waiter = Thread.currentThread();
            var since = System.nanoTime();
            var interrupted = false;
            heedSignal(LOCAL.get(), waited);
            while (state < DONE) {
                pause(this, since, sequence, waited, false);
                interrupted |= keepsInterrupt(waited);
            }
            waiter = null;
            Uninterruptible.restore(interrupted);
        }
    }

    /**
     * The handle of a started computation that stops when its call is interrupted or it is canceled.
     *
     * @param <T> the result type
     * @param <X> the checked exception the computation may throw, other than {@link InterruptedException}
     */
    public static final class InterruptiblePending<T, X extends Exception> {
        /**
         * The computation.
         */
        private final Pending<T, Exception> pending;

        /**
         * Creates the handle of a started computation.
         *
         * @param pending the computation, interruptible
         */
        private InterruptiblePending(Pending<T, Exception> pending) {
            this.pending = pending;
        }

        /**
         * Returns an array of handles, all {@code null}, for computations of one type.
         *
         * @param length the length of the array
         * @param <T> the result type
         * @param <X> the checked exception the computations may throw
         * @return the array
         */
        @SuppressWarnings("unchecked")
        public static <T, X extends Exception> InterruptiblePending<T, X>[] array(int length) {
            return (InterruptiblePending<T, X>[]) new InterruptiblePending<?, ?>[length];
        }

        /**
         * Waits for the computation, running it on the calling thread if no helper has started it, and returns its
         * result.
         *
         * <p>An interrupt of the calling thread while it waits asks the computation to stop; the wait still lasts
         * until the computation ends, and then throws.
         *
         * @return the result
         * @throws IllegalStateException if the computation was canceled
         * @throws X if the computation threw it
         * @throws RuntimeException if the computation threw one
         * @throws Error if the computation threw one
         * @throws InterruptedException if the stop of the computation was requested, or it threw one
         */
        public T join() throws X, InterruptedException {
            ParallelBands.<X>rethrowInterruptibly(pending.finish(), pending.stop);
            return pending.result;
        }

        /**
         * Waits for the computation, running it on the calling thread if no helper has started it, and returns its
         * failure instead of throwing it.
         *
         * <p>An interrupt of the calling thread while it waits asks the computation to stop, as in {@link #join()}.
         *
         * <p>Once the stop of the computation was requested, the failure is reported as the stop: the
         * computation's own {@link InterruptedException}, a new one in which its checked failure is suppressed, or
         * a new one when it completed; an unchecked failure, a bug, is returned with a new
         * {@link InterruptedException} suppressed in it, so that whoever reports it sets the interrupt status
         * again, since the stop request consumed it.
         *
         * @return what the computation threw, as described, or {@code null} if it completed and was not stopped
         * @throws IllegalStateException if the computation was canceled
         */
        public Throwable awaitFailure() {
            return stopped(pending.finish(), pending.stop);
        }

        /**
         * Returns whether a thread has started the computation, or it finished or was canceled.
         *
         * <p>The value is a snapshot: a computation reported as not started may start at once.
         *
         * @return {@code false} while the computation waits for a thread to claim it
         */
        public boolean started() {
            return pending.started();
        }

        /**
         * Prevents the computation from running if no thread has started it, without waiting.
         *
         * @return {@code true} if the computation will never run, {@code false} if a thread started it (it may
         * still be running) or it already finished
         */
        public boolean tryCancel() {
            return pending.tryCancel();
        }

        /**
         * Prevents the computation from running if no thread has started it, and otherwise asks it to stop at its
         * next unit and waits for it, ignoring its failure.
         */
        public void cancel() {
            pending.cancel();
        }
    }

    /**
     * The handle of a started computation that reads an input of any kind and stops when its call is interrupted
     * or it is canceled.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait for the input
     */
    public static final class InputPending<X extends Exception, Y extends Exception> {
        /**
         * The computation.
         */
        private final Pending<Void, Exception> pending;

        /**
         * Creates the handle of a started computation.
         *
         * @param pending the computation, interruptible
         */
        private InputPending(Pending<Void, Exception> pending) {
            this.pending = pending;
        }

        /**
         * Waits for the computation, running it on the calling thread if no helper has started it.
         *
         * <p>An interrupt of the calling thread while it waits asks the computation to stop; the wait still lasts
         * until the computation ends, and then throws.
         *
         * @throws IllegalStateException if the computation was canceled
         * @throws X if the computation failed reading its input
         * @throws MediaException if the computation threw one
         * @throws Y if the computation was interrupted while it waited for its input
         * @throws InterruptedException if the stop of the computation was requested
         */
        public void join() throws X, MediaException, Y, InterruptedException {
            ParallelBands.<X, Y>rethrowInput(pending.finish(), pending.stop);
        }

        /**
         * Prevents the computation from running if no thread has started it, and otherwise asks it to stop at its
         * next unit and waits for it, ignoring its failure.
         */
        public void cancel() {
            pending.cancel();
        }
    }
}

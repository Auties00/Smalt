package com.github.auties00.smalt.capture.harness.sim;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.function.BooleanSupplier;

/**
 * The clock of a simulated world, which moves only while every thread of the world waits, so that a scenario of
 * minutes takes no time and runs the same on a busy machine.
 *
 * <p>One thread, the scenario's, drives the world: while it waits, it moves the clock to the next moment something is
 * due, runs the events of the devices and lets the waiting threads that are due go on, one after another.
 */
public final class VirtualTime {
    /** The longest a thread may compute, in real time, before the world counts as hung. */
    private static final long HUNG_MILLIS = 60_000;

    private static final long START = 1_000_000_000_000L;

    private static final Object LOCK = new Object();

    private static final Thread DRIVER = Thread.currentThread();

    private static final List<Waiter> WAITERS = new ArrayList<>();

    private static final PriorityQueue<Event> EVENTS = new PriorityQueue<>();

    private static final Map<Thread, Boolean> PERMITS = new IdentityHashMap<>();

    /** The waiters of each condition or monitor, by what a signal has them do. */
    private static final Map<Object, List<Runnable>> SIGNALS = new IdentityHashMap<>();

    /** The threads the world's code started; another one, such as a worker of a pool, waits in real time. */
    private static final Set<Thread> MEMBERS = new HashSet<>();

    private static final Set<Thread> ENDED = new HashSet<>();

    private static long now = START;

    private static long order;

    /** The threads of the world that compute, but for the driver. */
    private static int active;

    private static boolean ended;

    private static final class Waiter {
        private final long due;
        private final BooleanSupplier ready;
        private boolean woken;

        private Waiter(long due, BooleanSupplier ready) {
            this.due = due;
            this.ready = ready;
        }
    }

    private record Event(long due, long order, Runnable action) implements Comparable<Event> {
        @Override
        public int compareTo(Event other) {
            return due != other.due ? Long.compare(due, other.due) : Long.compare(order, other.order);
        }
    }

    /** Ends the threads of an abandoned world. */
    private static final class Ended extends Error {
        private Ended() {
            super("the simulation has ended", null, false, false);
        }
    }

    private VirtualTime() {
        throw new AssertionError();
    }

    /**
     * Returns random bits for a frame of a sound, always the same ones, so that no stretch of a sound is like another;
     * SplitMix64's mixing, since a plain product repeats itself nearly at some distances.
     *
     * @param frame the frame
     * @param sound the number of the sound
     */
    static long hash(long frame, int sound) {
        var mixed = frame * 0x9E3779B97F4A7C15L + sound * 0xD1B54A32D192ED03L;
        mixed = (mixed ^ mixed >>> 30) * 0xBF58476D1CE4E5B9L;
        mixed = (mixed ^ mixed >>> 27) * 0x94D049BB133111EBL;
        return mixed ^ mixed >>> 31;
    }

    /** {@return the time since the world began, in nanoseconds} */
    public static long elapsed() {
        synchronized (LOCK) {
            return now - START;
        }
    }

    /**
     * Runs an action on the driving thread at a time of the world.
     *
     * @param due the time, as {@link #nanoTime()} gives it
     * @param action the action, which must not wait
     */
    public static void at(long due, Runnable action) {
        synchronized (LOCK) {
            EVENTS.add(new Event(Math.max(due, now), order++, action));
        }
    }

    /**
     * Lets the world run for a while; called by the scenario.
     *
     * @param duration how long
     */
    public static void advance(Duration duration) {
        block(nanoTime() + duration.toNanos(), () -> false);
    }

    /**
     * Lets the world run until something holds; called by the scenario.
     *
     * @param limit the longest to run
     * @param condition the condition
     * @return whether it came to hold
     */
    public static boolean advanceUntil(Duration limit, BooleanSupplier condition) {
        block(nanoTime() + limit.toNanos(), condition);
        return condition.getAsBoolean();
    }

    /** Ends the world: every thread that waits, or comes to wait, ends. */
    public static void shutdown() {
        synchronized (LOCK) {
            ended = true;
            LOCK.notifyAll();
        }
    }

    /**
     * Waits until a condition holds or a time comes.
     *
     * @param due the time
     * @param ready the condition, asked while no thread of the world computes
     */
    static void block(long due, BooleanSupplier ready) {
        if (Thread.currentThread() == DRIVER) {
            drive(due, ready);
            return;
        }
        synchronized (LOCK) {
            if (!MEMBERS.contains(Thread.currentThread())) {
                while (now < due && !ready.getAsBoolean()) {
                    uninterruptedWait(1);
                }
                return;
            }
            var waiter = new Waiter(due, ready);
            WAITERS.add(waiter);
            active--;
            LOCK.notifyAll();
            while (!waiter.woken) {
                uninterruptedWait(0);
            }
        }
    }

    private static void drive(long due, BooleanSupplier ready) {
        while (true) {
            Runnable action;
            synchronized (LOCK) {
                settle();
                if (ready.getAsBoolean() || now >= due) {
                    return;
                }
                var next = due;
                for (var waiter : WAITERS) {
                    next = Math.min(next, waiter.due);
                }
                if (!EVENTS.isEmpty()) {
                    next = Math.min(next, EVENTS.peek().due());
                }
                if (next == Long.MAX_VALUE) {
                    throw new IllegalStateException("every thread of the simulation waits for ever");
                }
                now = Math.max(now, next);
                action = !EVENTS.isEmpty() && EVENTS.peek().due() <= now ? EVENTS.remove().action() : null;
            }
            if (action != null) {
                action.run();
            }
        }
    }

    /** Lets the threads that may go on do so, one at a time, until every one waits for something still to come. */
    private static void settle() {
        while (true) {
            var limit = System.currentTimeMillis() + HUNG_MILLIS;
            while (active > 0) {
                var left = limit - System.currentTimeMillis();
                if (left <= 0) {
                    throw new IllegalStateException("a thread of the simulation does not come to wait");
                }
                uninterruptedWait(left);
            }
            Waiter found = null;
            for (var waiter : WAITERS) {
                if (now >= waiter.due || waiter.ready.getAsBoolean()) {
                    found = waiter;
                    break;
                }
            }
            if (found == null) {
                return;
            }
            WAITERS.remove(found);
            found.woken = true;
            active++;
            LOCK.notifyAll();
        }
    }

    private static void uninterruptedWait(long millis) {
        if (ended) {
            throw new Ended();
        }
        try {
            LOCK.wait(millis);
        } catch (InterruptedException ignored) {
            // no simulated scenario interrupts a thread
        }
        if (ended) {
            throw new Ended();
        }
    }

    private static Runnable body(Runnable work) {
        return () -> {
            try {
                work.run();
            } catch (Ended end) {
                // the scenario is over
            } catch (Throwable failure) {
                SimLinker.fail(failure);
            } finally {
                synchronized (LOCK) {
                    ENDED.add(Thread.currentThread());
                    if (MEMBERS.remove(Thread.currentThread())) {
                        active--;
                    }
                    LOCK.notifyAll();
                }
            }
        };
    }

    @Replaces
    public static long nanoTime() {
        synchronized (LOCK) {
            return now;
        }
    }

    @Replaces
    public static long currentTimeMillis() {
        return nanoTime() / 1_000_000;
    }

    @Replaces
    public static void sleep(long millis) {
        block(nanoTime() + millis * 1_000_000, () -> false);
    }

    @Replaces
    public static Thread start(Thread.Builder builder, Runnable work) {
        var thread = builder.unstarted(body(work));
        start(thread);
        return thread;
    }

    @Replaces
    public static Thread unstarted(Thread.Builder builder, Runnable work) {
        return builder.unstarted(body(work));
    }

    @Replaces
    public static void start(Thread thread) {
        synchronized (LOCK) {
            MEMBERS.add(thread);
            active++;
        }
        thread.start();
    }

    @Replaces
    public static void join(Thread thread) {
        block(Long.MAX_VALUE, () -> ENDED.contains(thread));
    }

    @Replaces
    public static boolean join(Thread thread, Duration timeout) {
        block(nanoTime() + timeout.toNanos(), () -> ENDED.contains(thread));
        synchronized (LOCK) {
            return ENDED.contains(thread);
        }
    }

    @Replaces
    public static boolean isAlive(Thread thread) {
        synchronized (LOCK) {
            return thread.isAlive() && !ENDED.contains(thread);
        }
    }

    @Replaces
    public static void park() {
        parkUntil(Long.MAX_VALUE);
    }

    @Replaces
    public static void park(Object blocker) {
        parkUntil(Long.MAX_VALUE);
    }

    @Replaces
    public static void parkNanos(long nanos) {
        parkUntil(nanoTime() + nanos);
    }

    @Replaces
    public static void parkNanos(Object blocker, long nanos) {
        parkUntil(nanoTime() + nanos);
    }

    private static void parkUntil(long due) {
        var thread = Thread.currentThread();
        block(due, () -> PERMITS.containsKey(thread));
        synchronized (LOCK) {
            PERMITS.remove(thread);
        }
    }

    @Replaces
    public static void unpark(Thread thread) {
        synchronized (LOCK) {
            if (thread != null) {
                PERMITS.put(thread, true);
            }
        }
    }

    @Replaces
    public static void await(CountDownLatch latch) {
        block(Long.MAX_VALUE, () -> latch.getCount() == 0);
    }

    @Replaces
    public static boolean await(CountDownLatch latch, long timeout, TimeUnit unit) {
        block(nanoTime() + unit.toNanos(timeout), () -> latch.getCount() == 0);
        return latch.getCount() == 0;
    }

    @Replaces
    public static void await(Condition condition) {
        // the real wait gives the lock of the condition back
        awaitSignal(condition, Long.MAX_VALUE, () -> condition.await(1, TimeUnit.MILLISECONDS));
    }

    @Replaces
    public static long awaitNanos(Condition condition, long nanos) {
        var due = nanoTime() + nanos;
        awaitSignal(condition, due, () -> condition.await(1, TimeUnit.MILLISECONDS));
        return due - nanoTime();
    }

    @Replaces
    public static void signalAll(Condition condition) {
        signal(condition);
    }

    @Replaces
    public static void wait(Object monitor, long millis) {
        awaitSignal(monitor, millis == 0 ? Long.MAX_VALUE : nanoTime() + millis * 1_000_000, () -> monitor.wait(1));
    }

    @Replaces
    public static void wait(Object monitor) {
        wait(monitor, 0);
    }

    @Replaces
    public static void notifyAll(Object monitor) {
        signal(monitor);
    }

    private interface RealWait {
        void run() throws InterruptedException;
    }

    private static void awaitSignal(Object source, long due, RealWait wait) {
        if (Thread.currentThread() == DRIVER) {
            throw new IllegalStateException("the scenario itself must not wait for a signal: ask again later instead");
        }
        var signalled = new boolean[1];
        var waiter = new Waiter(due, () -> signalled[0]);
        synchronized (LOCK) {
            SIGNALS.computeIfAbsent(source, _ -> new ArrayList<>()).add(() -> signalled[0] = true);
            WAITERS.add(waiter);
            active--;
            LOCK.notifyAll();
        }
        while (true) {
            synchronized (LOCK) {
                if (ended) {
                    throw new Ended();
                }
                if (waiter.woken) {
                    return;
                }
            }
            try {
                wait.run();
            } catch (InterruptedException ignored) {
                // no simulated scenario interrupts a thread
            }
        }
    }

    private static void signal(Object source) {
        synchronized (LOCK) {
            var waiting = SIGNALS.remove(source);
            if (waiting != null) {
                waiting.forEach(Runnable::run);
            }
        }
    }
}

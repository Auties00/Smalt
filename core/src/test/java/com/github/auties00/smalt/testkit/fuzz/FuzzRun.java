package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.exception.MediaException;

import com.github.auties00.smalt.testkit.Throwing;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The run of one fuzz target over one input: the steps it took and the failures they threw.
 *
 * <p>A step that throws a failure of the family the target's entry point reports ({@link MediaException} unless the
 * run was {@linkplain Fuzz#start(String, Class) started} with another), or an {@link IOException} such as the
 * {@link java.io.EOFException} of an input that ends early, is rejected and the run goes on, unless the
 * exception hides an internal failure ({@link Fuzz#check}); any other throwable propagates. Instances are not
 * thread-safe.
 */
public final class FuzzRun {
    private final String target;
    private final Class<? extends Exception> family;
    private final boolean thorough;
    private final Long place;
    private final List<String> rejections = new ArrayList<>();
    private final List<Throwable> found;
    private final java.util.Map<String, Integer> checks = new java.util.LinkedHashMap<>();
    private final List<String> leftOut = new ArrayList<>();
    private final java.util.Map<String, String> refused = new java.util.LinkedHashMap<>();
    private int accepted;
    private long outputs;
    private String skipped;

    FuzzRun(String target, Class<? extends Exception> family, boolean thorough, List<Throwable> found, Long place) {
        this.place = place;
        this.target = target;
        this.family = family;
        this.thorough = thorough;
        this.found = found;
    }

    /**
     * Returns whether one of several costly alternative steps runs on an input.
     *
     * <p>A thorough run ({@link Fuzz#thorough(boolean)}) runs every alternative; otherwise exactly one runs, chosen
     * by a hash of the input, so the choice is the same every time the input runs.
     *
     * @param data the input
     * @param choice the alternative, from 0 to {@code choices - 1}
     * @param choices the number of alternatives
     * @return {@code true} if the alternative runs
     */
    public boolean sampled(byte[] data, int choice, int choices) {
        if (thorough || Integer.remainderUnsigned(hash(data), choices) == choice) {
            return true;
        }
        leftOut.add("way " + (choice + 1) + " of " + choices);
        return false;
    }

    /**
     * Returns a time at which an input is sought.
     *
     * <p>It follows from the input, so that mutations reach every part of a file and a replay seeks the same. Where the caller
     * gave a place ({@link Fuzz#all(Fuzz.Target, List, long)}) it is that share of the time: then a file that another writer, or a
     * fixed one, makes of the same sound is sought at the same places, though its bytes and its length are a little different.
     *
     * @param data the input
     * @param end the time it has to be below
     */
    long place(byte[] data, long end) {
        return place == null ? Integer.toUnsignedLong(hash(data)) % end : (long) ((place >>> 11) * 0x1p-53 * end);
    }

    /**
     * Returns the hash of an input that chooses what is tried on it: without the serial numbers of Ogg streams, which are random
     * in every file a muxer writes, and the sums of the pages over them, so that the same sound is tried the same way.
     *
     * @param data the input
     */
    static int hash(byte[] data) {
        if (data.length < 4 || data[0] != 'O' || data[1] != 'g' || data[2] != 'g' || data[3] != 'S') {
            return Arrays.hashCode(data);
        }
        var same = data.clone();
        for (var at = 0; at + 27 <= data.length; at++) {
            if (data[at] == 'O' && data[at + 1] == 'g' && data[at + 2] == 'g' && data[at + 3] == 'S') {
                Arrays.fill(same, at + 14, at + 18, (byte) 0);
                Arrays.fill(same, at + 22, at + 26, (byte) 0);
            }
        }
        return Arrays.hashCode(same);
    }

    /** {@return how often each check ran, by its name, in the order of the first time} */
    public java.util.Map<String, Integer> checks() {
        return checks;
    }

    /**
     * Records that Smalt says that it does not support something, so that the table of all inputs lists it and holds it to
     * what the documentation promises.
     *
     * @param what what it was asked for
     * @param how the exception, or the method that said no
     */
    public void refuse(String what, String how) {
        refused.putIfAbsent(what, how);
    }

    /** {@return what Smalt refused as not supported, each with the exception or the method that said no} */
    public java.util.Map<String, String> refused() {
        return refused;
    }

    /** {@return the ways a hash of the input left out, none in a thorough run} */
    public List<String> leftOut() {
        return List.copyOf(leftOut);
    }

    /**
     * Runs one check inside a step. What it finds ends the step, or under {@link Fuzz#all} is kept, so that the checks
     * after it run too; an exception of the family is for the step in either case.
     *
     * @param name the name of the check, for the counts
     * @param check the check
     */
    void check(String name, Throwing.Runnable check) throws Exception {
        checks.merge(name, 1, Integer::sum);
        try {
            check.run();
        } catch (Throwable thrown) {
            if (family.isInstance(thrown) || thrown instanceof IOException) {
                throw (Exception) thrown;
            }
            keep(thrown);
        }
    }

    /**
     * Runs one step of the target.
     *
     * @param name the name of the step, for messages
     * @param action the step
     * @return {@code true} if the step completed, {@code false} if it threw a failure of the family
     */
    public boolean step(String name, Throwing.Runnable action) throws Exception {
        checks.merge(name, 1, Integer::sum);
        try {
            action.run();
            accepted++;
            return true;
        } catch (Throwable thrown) {
            if (!family.isInstance(thrown) && !(thrown instanceof IOException)) {
                keep(thrown);
                return false;
            }
            rejected(name, (Exception) thrown);
            return false;
        }
    }

    /**
     * Runs one step of the target that computes a value.
     *
     * @param <T> the type of the value
     * @param name the name of the step, for messages
     * @param action the step
     * @return the value, or empty if the step threw a failure of the family or returned {@code null}
     */
    public <T> Optional<T> value(String name, Throwing.Supplier<T> action) throws Exception {
        checks.merge(name, 1, Integer::sum);
        try {
            var value = action.get();
            accepted++;
            return Optional.ofNullable(value);
        } catch (Throwable thrown) {
            if (!family.isInstance(thrown) && !(thrown instanceof IOException)) {
                keep(thrown);
                return Optional.empty();
            }
            rejected(name, (Exception) thrown);
            return Optional.empty();
        }
    }

    /**
     * Runs one step whose support depends on the format of the input, such as a metadata edit a format cannot
     * store: a {@link MediaException.Unsupported} is not a rejection.
     *
     * @param <T> the type of the value
     * @param name the name of the step, for messages
     * @param action the step
     * @return the value, or empty if the step threw a {@link MediaException} or returned {@code null}
     */
    public <T> Optional<T> optional(String name, Throwing.Supplier<T> action) throws Exception {
        checks.merge(name, 1, Integer::sum);
        try {
            var value = action.get();
            accepted++;
            return Optional.ofNullable(value);
        } catch (MediaException.Unsupported exception) {
            Fuzz.check(target + ": " + name, exception);
            refuse(name, exception.getClass().getSimpleName());
            return Optional.empty();
        } catch (MediaException | IOException exception) {
            rejected(name, exception);
            return Optional.empty();
        } catch (Throwable thrown) {
            keep(thrown);
            return Optional.empty();
        }
    }

    /** Keeps what a step found for {@link Fuzz#all}, or ends the run with it. */
    private void keep(Throwable thrown) throws Exception {
        if (found == null || thrown instanceof InterruptedException) {
            if (thrown instanceof Error error) {
                throw error;
            }
            throw (Exception) thrown;
        }
        found.add(thrown);
    }

    private void rejected(String name, Exception exception) {
        Fuzz.check(target + ": " + name, exception);
        rejections.add(name + ": " + exception);
    }

    /**
     * Records that the input is not of the kind the target reads, so the target stopped before its steps.
     *
     * @param reason why the input was skipped
     */
    public void skip(String reason) {
        skipped = reason;
    }

    /**
     * Records a rejection that did not come from an exception of the family, because the target itself refuses the
     * input before it reaches Smalt. An output that fails a check is never a rejection but an {@link AssertionError},
     * and an unchecked exception of Smalt goes through {@link #accept}.
     *
     * @param reason what was rejected
     */
    public void reject(String reason) {
        rejections.add(reason);
    }

    /**
     * Records an unchecked exception that Smalt documents for an input of this kind, as a rejection. An unchecked
     * exception caused by an input is a finding; the few accepted ones are listed, each with its reason and whether the
     * owner approved it, in {@link FuzzDifferences}, and {@code fuzz.py} names those not approved yet in every run.
     *
     * @param id the entry of the list
     * @param exception the exception
     */
    public void accept(String id, RuntimeException exception) {
        FuzzDifferences.require(id);
        rejections.add(id + ": " + exception);
    }

    /**
     * Counts one output of the entry point: a decoded picture, frame or audio buffer, or a demuxed packet.
     */
    public void output() {
        outputs++;
    }

    /**
     * {@return the outputs counted by {@link #output()}}
     */
    public long outputs() {
        return outputs;
    }

    /**
     * {@return whether the target ran at least one step and every step completed}
     */
    public boolean fullyAccepted() {
        return skipped == null && rejections.isEmpty() && accepted > 0;
    }

    /**
     * {@return the steps that completed}
     */
    public int accepted() {
        return accepted;
    }

    /**
     * {@return the rejected steps, each as its name and the exception}
     */
    public List<String> rejections() {
        return List.copyOf(rejections);
    }

    @Override
    public String toString() {
        if (skipped != null) {
            return target + ": skipped (" + skipped + ")";
        }
        return target + ": " + accepted + " steps accepted, " + outputs + " outputs, rejected " + rejections;
    }
}

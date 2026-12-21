package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.audio.process.AudioFifo;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Queues the converted output of an {@link AudioStreamDecoder} in order: planar samples, and runs of silence held as
 * their length, so that the silence filling a gap takes no memory.
 *
 * <p>Planes passed in and out are {@code float[][]} for {@link SampleFormat#FLOAT}, {@code int[][]} for
 * {@link SampleFormat#INTEGER} and {@code double[][]} for {@link SampleFormat#DOUBLE}. Arguments are not checked.
 * Instances are not thread-safe.
 */
final class OutputQueue {
    /**
     * The representation of the samples.
     */
    private final SampleFormat format;

    /**
     * The number of channels.
     */
    private final int channels;

    /**
     * The parts of the queue, oldest first: an {@link AudioFifo} or {@link SampleFifo} of samples, or a
     * one-element {@code long[]} holding the length of a run of silence. The last queue of samples stays when it is
     * emptied, so that it is reused.
     */
    private final ArrayDeque<Object> parts = new ArrayDeque<>();

    /**
     * The number of queued frames.
     */
    private long size;

    /**
     * Creates an empty queue.
     *
     * @param format the representation of the samples
     * @param channels the number of channels
     */
    OutputQueue(SampleFormat format, int channels) {
        this.format = format;
        this.channels = channels;
        parts.add(samples());
    }

    /**
     * {@return the number of queued frames, at most {@link Integer#MAX_VALUE}}
     */
    int size() {
        return (int) Math.min(size, Integer.MAX_VALUE);
    }

    /**
     * Appends frames copied from planes.
     *
     * @param planes the source planes, one per channel
     * @param offset the index of the first frame to copy
     * @param frames the number of frames to copy
     */
    void write(Object planes, int offset, int frames) {
        if (frames <= 0) {
            return;
        }
        var last = parts.peekLast();
        if (!(last instanceof AudioFifo) && !(last instanceof SampleFifo)) {
            last = samples();
            parts.addLast(last);
        }
        if (last instanceof AudioFifo fifo) {
            fifo.write((float[][]) planes, offset, frames);
        } else {
            ((SampleFifo) last).write((Object[]) planes, offset, frames);
        }
        size += frames;
    }

    /**
     * Appends frames of silence.
     *
     * @param frames the number of frames
     */
    void writeSilence(long frames) {
        if (frames <= 0) {
            return;
        }
        if (parts.peekLast() instanceof long[] run) {
            run[0] += frames;
        } else {
            parts.addLast(new long[]{frames});
        }
        size += frames;
    }

    /**
     * Removes up to {@code frames} of the oldest frames, copying them into planes.
     *
     * @param output the destination planes, one per channel
     * @param offset the index of the first frame written
     * @param frames the largest number of frames to remove
     * @return the number of frames removed
     */
    int read(Object output, int offset, int frames) {
        var done = 0;
        while (done < frames && size > 0) {
            var first = parts.peekFirst();
            int count;
            if (first instanceof long[] run) {
                count = (int) Math.min(frames - done, run[0]);
                silence(output, offset + done, count);
                run[0] -= count;
                if (run[0] == 0) {
                    parts.removeFirst();
                }
            } else {
                count = first instanceof AudioFifo fifo ? fifo.read((float[][]) output, offset + done, frames - done)
                        : ((SampleFifo) first).read((Object[]) output, offset + done, frames - done);
                if (count == 0) {
                    // an emptied queue of samples that other parts follow
                    parts.removeFirst();
                    continue;
                }
            }
            done += count;
            size -= count;
        }
        return done;
    }

    /**
     * Writes silence into planes.
     *
     * @param output the destination planes
     * @param offset the index of the first frame written
     * @param frames the number of frames
     */
    private void silence(Object output, int offset, int frames) {
        for (var channel = 0; channel < channels; channel++) {
            switch (format) {
                case FLOAT -> Arrays.fill(((float[][]) output)[channel], offset, offset + frames, 0f);
                case INTEGER -> Arrays.fill(((int[][]) output)[channel], offset, offset + frames, 0);
                case DOUBLE -> Arrays.fill(((double[][]) output)[channel], offset, offset + frames, 0d);
            }
        }
    }

    /**
     * {@return an empty queue of samples of the format}
     */
    private Object samples() {
        return switch (format) {
            case FLOAT -> new AudioFifo(channels);
            case INTEGER -> new SampleFifo(int.class, channels);
            case DOUBLE -> new SampleFifo(double.class, channels);
        };
    }

    /**
     * Returns whether a slice of planes holds silence only, every sample a positive zero.
     *
     * @param planes the samples, one plane per channel
     * @param offset the index of the first frame
     * @param frames the number of frames
     * @return {@code true} when every sample is zero
     */
    boolean silent(Object planes, int offset, int frames) {
        var array = (Object[]) planes;
        for (var channel = 0; channel < channels; channel++) {
            switch (array[channel]) {
                case float[] plane -> {
                    for (var index = offset; index < offset + frames; index++) {
                        if (Float.floatToRawIntBits(plane[index]) != 0) {
                            return false;
                        }
                    }
                }
                case int[] plane -> {
                    for (var index = offset; index < offset + frames; index++) {
                        if (plane[index] != 0) {
                            return false;
                        }
                    }
                }
                case double[] plane -> {
                    for (var index = offset; index < offset + frames; index++) {
                        if (Double.doubleToRawLongBits(plane[index]) != 0) {
                            return false;
                        }
                    }
                }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }
}

package com.github.auties00.smalt.audio.aac.internal.usac;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;

import java.util.Arrays;

/**
 * Codes quantized spectra with the context-adaptive arithmetic coder of USAC ({@code ac_spectral_data}, ISO/IEC
 * 23003-3 subclause 7.4) and keeps the context of one channel between frames, mirroring {@link ArithmeticDecoder}
 * state for state.
 *
 * <p>The coder is the 16-bit integer arithmetic coder the decoder inverts: each symbol narrows the interval by its
 * cumulative frequency (14-bit precision), the interval is renormalized by doubling with the pending (follow) bits of
 * a straddling interval, and the code ends with two bits that select a quarter of the final interval, so the decoder,
 * which reads 16 bits ahead and steps back 14 bits at the end, stops exactly after them. The sign bits of the window's
 * non-zero lines follow. When the lines after the last non-zero 2-tuple cost more as coded zeros than as the stop
 * symbol (an escape followed by a zero 2-tuple), the coder emits the stop symbol instead.
 *
 * <p>Instances are not thread-safe.
 */
public final class ArithmeticEncoder {
    private static final int CODE_BITS = 16;
    private static final int STAT_BITS = 14;
    private static final int Q4 = (1 << CODE_BITS) - 1;
    private static final int Q1 = Q4 / 4 + 1;
    private static final int Q2 = 2 * Q1;
    private static final int Q3 = 3 * Q1;
    private static final int ESCAPE = 16;
    private static final int CAPACITY = 1024 / 2 + 4;

    /**
     * The context magnitude of each 2-tuple, offset by 2, as {@link ArithmeticDecoder} keeps it.
     */
    private final int[] context = new int[CAPACITY];

    /**
     * The context magnitude each 2-tuple had in the previous spectrum, offset by 2.
     */
    private final int[] previous = new int[CAPACITY];

    private final int[] scratch = new int[CAPACITY];
    private final int[] scratchPrevious = new int[CAPACITY];

    /**
     * The number of lines of the previously coded spectrum.
     */
    private int previousSize;

    /**
     * The context the decoder holds after the last {@link #commit() committed} frame.
     */
    private final int[] committedContext = new int[CAPACITY];

    /**
     * The previous-spectrum context the decoder holds after the last committed frame.
     */
    private final int[] committedPrevious = new int[CAPACITY];

    /**
     * The number of lines of the last committed frame's spectrum.
     */
    private int committedSize;

    private int low;
    private int high;
    private int follow;
    private int bits;
    private MsbBitWriter writer;

    /**
     * Creates an encoder with a reset context.
     */
    public ArithmeticEncoder() {
    }

    /**
     * Starts coding a frame from the context of the last {@link #commit() committed} frame, so that a frame can be
     * coded several times, to count its bits, before the coded version is committed; then {@link #prepare prepares}
     * the context for the frame's spectrum.
     *
     * @param size the number of lines of the spectrum or of one of its windows
     * @param reset whether the context is reset
     */
    public void begin(int size, boolean reset) {
        System.arraycopy(committedContext, 0, context, 0, CAPACITY);
        System.arraycopy(committedPrevious, 0, previous, 0, CAPACITY);
        previousSize = committedSize;
        prepare(size, reset);
    }

    /**
     * Keeps the context the frame coded since the last {@link #begin} leaves, which the decoder holds after decoding
     * it, as the one the next frame starts from.
     */
    public void commit() {
        System.arraycopy(context, 0, committedContext, 0, CAPACITY);
        System.arraycopy(previous, 0, committedPrevious, 0, CAPACITY);
        committedSize = previousSize;
    }

    /**
     * Prepares the context for a spectrum of {@code size} lines: resets it, as an independent frame or
     * {@code arith_reset_flag} requests, or maps the previous spectrum's context to the new resolution.
     *
     * @param size the number of lines of the spectrum or of one of its windows
     * @param reset whether the context is reset
     */
    public void prepare(int size, boolean reset) {
        if (reset) {
            Arrays.fill(context, 0);
            Arrays.fill(previous, 0);
        } else {
            var count = previousSize / 2 + 4;
            System.arraycopy(context, 0, scratch, 0, count);
            System.arraycopy(previous, 0, scratchPrevious, 0, count);
            var ratio = (float) previousSize / (float) size;
            for (var i = 0; i < size / 2; i++) {
                var k = (int) ((float) i * ratio);
                context[2 + i] = scratch[2 + k];
                previous[2 + i] = scratchPrevious[2 + k];
            }
            context[size / 2 + 2] = scratch[previousSize / 2 + 2];
            previous[size / 2 + 2] = scratchPrevious[previousSize / 2 + 2];
            context[size / 2 + 3] = scratch[previousSize / 2 + 3];
            previous[size / 2 + 3] = scratchPrevious[previousSize / 2 + 3];
        }
        previousSize = size;
    }

    /**
     * Marks a spectrum that codes no lines ({@code max_sfb} 0): every context magnitude becomes 1.
     *
     * @param size the number of lines of the spectrum or window
     */
    public void markEmpty(int size) {
        for (var i = 0; i < size / 2; i++) {
            context[i + 2] = 1;
        }
    }

    /**
     * Codes the 2-tuples of one spectrum or window, followed by the sign bits of its non-zero lines.
     *
     * <p>{@code count} 2-tuples are coded, as {@code lg / 2} of the decoder; the remaining ones up to {@code total}
     * must be zero.
     *
     * @param lines the quantized lines
     * @param offset the index of the window's first line in {@code lines}
     * @param count the number of coded 2-tuples, at least 1
     * @param total the number of 2-tuples of the spectrum or window
     * @param writer the bit sink, or {@code null} to count the bits only
     * @return the number of bits of the arithmetic code and the sign bits
     */
    public int encode(int[] lines, int offset, int count, int total, MsbBitWriter writer) {
        for (var i = 0; i < total; i++) {
            previous[i + 2] = context[i + 2];
            context[i + 2] = 1;
        }
        this.writer = writer;
        low = 0;
        high = Q4;
        follow = 0;
        bits = 0;
        var last = -1;
        for (var i = count - 1; i >= 0; i--) {
            if (lines[offset + 2 * i] != 0 || lines[offset + 2 * i + 1] != 0) {
                last = i;
                break;
            }
        }
        var state = previous[2] << 12;
        for (var i = 0; i < count; i++) {
            var q = i + 2;
            state = state >> 4;
            state += previous[q + 1] << 12;
            state = (state & 0xFFF0) + context[q - 1];
            var s = state;
            if (i > 3 && context[q - 1] + context[q - 2] + context[q - 3] < 5) {
                s += 0x10000;
            }
            if (i == last + 1 && stopCheaper(i, count, state, s)) {
                symbol(ArithmeticTables.MODELS[ArithmeticDecoder.model(s)], ESCAPE);
                symbol(ArithmeticTables.MODELS[ArithmeticDecoder.model(s + (1 << 17))], 0);
                break;
            }
            var a = Math.abs(lines[offset + 2 * i]);
            var b = Math.abs(lines[offset + 2 * i + 1]);
            var msbA = a;
            var msbB = b;
            var lev = 0;
            while (msbA > 3 || msbB > 3) {
                msbA >>= 1;
                msbB >>= 1;
                lev++;
            }
            for (var e = 0; e < lev; e++) {
                symbol(ArithmeticTables.MODELS[ArithmeticDecoder.model(s + (Math.min(e, 7) << 17))], ESCAPE);
            }
            symbol(ArithmeticTables.MODELS[ArithmeticDecoder.model(s + (Math.min(lev, 7) << 17))],
                    msbA | msbB << 2);
            if (a == 0 && b == 0) {
                context[q] = 1;
                continue;
            }
            for (var l = lev - 1; l >= 0; l--) {
                var model = msbA == 0 ? 1 : msbB == 0 ? 0 : 2;
                var bitA = a >> l & 1;
                var bitB = b >> l & 1;
                symbol(ArithmeticTables.LSB_MODELS[model], bitA | bitB << 1);
                msbA = msbA << 1 | bitA;
                msbB = msbB << 1 | bitB;
            }
            context[q] = Math.min(a + b + 1, 0xF);
        }
        follow++;
        emit(low < Q1 ? 0 : 1);
        for (var i = 0; i <= last; i++) {
            sign(lines[offset + 2 * i]);
            sign(lines[offset + 2 * i + 1]);
        }
        this.writer = null;
        return bits;
    }

    /**
     * Returns whether the stop symbol codes the zero 2-tuples from {@code from} to {@code count} in fewer bits than
     * coding them one by one, by their information content under the models.
     *
     * @param from the first zero 2-tuple
     * @param count the number of coded 2-tuples
     * @param state the context state of the first zero 2-tuple, before the significance adjustment
     * @param first the model state of the first zero 2-tuple
     * @return whether to emit the stop symbol
     */
    private boolean stopCheaper(int from, int count, int state, int first) {
        var stop = information(ArithmeticTables.MODELS[ArithmeticDecoder.model(first)], ESCAPE)
                + information(ArithmeticTables.MODELS[ArithmeticDecoder.model(first + (1 << 17))], 0);
        var zeros = information(ArithmeticTables.MODELS[ArithmeticDecoder.model(first)], 0);
        for (var i = from + 1; i < count && zeros < stop; i++) {
            var q = i + 2;
            state = state >> 4;
            state += previous[q + 1] << 12;
            state = (state & 0xFFF0) + context[q - 1];
            var s = state;
            if (i > 3 && context[q - 1] + context[q - 2] + context[q - 3] < 5) {
                s += 0x10000;
            }
            zeros += information(ArithmeticTables.MODELS[ArithmeticDecoder.model(s)], 0);
        }
        return stop < zeros;
    }

    /**
     * {@return the information content in bits of a symbol under a cumulative frequency table}
     */
    private static double information(int[] frequencies, int symbol) {
        var upper = symbol == 0 ? 1 << STAT_BITS : frequencies[symbol - 1];
        var width = Math.max(upper - frequencies[symbol], 1);
        return STAT_BITS - StrictMath.log(width) / StrictMath.log(2);
    }

    /**
     * Codes one symbol under a cumulative frequency table ({@code ari_encode}).
     */
    private void symbol(int[] frequencies, int symbol) {
        var range = high - low + 1;
        if (symbol > 0) {
            high = low + (range * frequencies[symbol - 1] >> STAT_BITS) - 1;
        }
        low += range * frequencies[symbol] >> STAT_BITS;
        while (true) {
            if (high < Q2) {
                emit(0);
            } else if (low >= Q2) {
                emit(1);
                low -= Q2;
                high -= Q2;
            } else if (low >= Q1 && high < Q3) {
                follow++;
                low -= Q1;
                high -= Q1;
            } else {
                break;
            }
            low += low;
            high += high + 1;
        }
    }

    /**
     * Writes a bit and the pending bits of the opposite value.
     */
    private void emit(int bit) {
        bits += 1 + follow;
        if (writer != null) {
            writer.write(bit, 1);
            while (follow > 0) {
                var run = Math.min(follow, 31);
                writer.write(bit == 0 ? (1 << run) - 1 : 0, run);
                follow -= run;
            }
        }
        follow = 0;
    }

    /**
     * Writes the sign bit of a non-zero line: 1 for positive.
     */
    private void sign(int line) {
        if (line != 0) {
            bits++;
            if (writer != null) {
                writer.write(line > 0 ? 1 : 0, 1);
            }
        }
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var context = this.context == null ? null : this.context.clone();
        var previous = this.previous == null ? null : this.previous.clone();
        var scratch = this.scratch == null ? null : this.scratch.clone();
        var scratchPrevious = this.scratchPrevious == null ? null : this.scratchPrevious.clone();
        var previousSize = this.previousSize;
        var committedContext = this.committedContext == null ? null : this.committedContext.clone();
        var committedPrevious = this.committedPrevious == null ? null : this.committedPrevious.clone();
        var committedSize = this.committedSize;
        var low = this.low;
        var high = this.high;
        var follow = this.follow;
        var bits = this.bits;
        var writer = this.writer;
        return () -> {
            if (context != null) {
                System.arraycopy(context, 0, this.context, 0, context.length);
            }
            if (previous != null) {
                System.arraycopy(previous, 0, this.previous, 0, previous.length);
            }
            if (scratch != null) {
                System.arraycopy(scratch, 0, this.scratch, 0, scratch.length);
            }
            if (scratchPrevious != null) {
                System.arraycopy(scratchPrevious, 0, this.scratchPrevious, 0, scratchPrevious.length);
            }
            this.previousSize = previousSize;
            if (committedContext != null) {
                System.arraycopy(committedContext, 0, this.committedContext, 0, committedContext.length);
            }
            if (committedPrevious != null) {
                System.arraycopy(committedPrevious, 0, this.committedPrevious, 0, committedPrevious.length);
            }
            this.committedSize = committedSize;
            this.low = low;
            this.high = high;
            this.follow = follow;
            this.bits = bits;
            this.writer = writer;
        };
    }
}

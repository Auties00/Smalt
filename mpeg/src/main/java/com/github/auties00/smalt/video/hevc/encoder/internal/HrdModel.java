package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.video.hevc.encoder.HevcRateControl;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;

import java.math.BigInteger;
import java.util.Arrays;

/**
 * Simulates the coded picture buffer of the hypothetical reference decoder a stream signals (ITU-T H.265 C.2 and
 * C.3), writes the buffering period and picture timing SEI messages of each access unit (D.2.2 and D.2.3) and
 * sizes the filler data that keeps a constant bitrate buffer from overflowing.
 *
 * <p>The decoder has one schedule: bits arrive at {@link #rate} bits per second into a buffer of the configured
 * size. The first access unit arrives from time 0 and is removed after its {@code nal_initial_cpb_removal_delay},
 * nine tenths of the buffer's duration; every later access unit is removed a whole number of clock ticks
 * ({@code num_units_in_tick / time_scale} seconds, one picture period) after the first. With {@code cbr_flag} 1 an
 * access unit starts to arrive as soon as the previous one has arrived, and the buffer never holds more than its
 * duration on the 90 kHz clock allows, so that every initial removal delay can be signaled; with {@code cbr_flag} 0
 * it starts no earlier than its removal time less the buffer's duration, the sum of
 * {@code nal_initial_cpb_removal_delay} and {@code nal_initial_cpb_removal_offset} (C.2.2). Every IRAP access unit
 * starts a buffering period whose {@code nal_initial_cpb_removal_delay} is the time from the arrival of the
 * previous access unit's last bit to its removal, rounded down to the 90 kHz clock (and at most the buffer's
 * duration with {@code cbr_flag} 0), so that the removal time the delay gives equals the nominal one (C.3.3).
 *
 * <p>The bits of an access unit are those of its byte stream form with four-byte start codes: every byte of a
 * packet, whose length prefixes count as the start codes they become. Every access unit starts with an access unit
 * delimiter and every IRAP access unit carries the parameter sets, in both packet formats, so the stream a
 * transport stream multiplexer makes of the packets is the stream the model checks.
 *
 * <p>For each access unit the engine calls {@link #begin}, which places it in time and returns the most bits that
 * arrive before its removal, writes the {@linkplain #appendDelimiter delimiter}, the parameter sets of an IRAP
 * access unit and the {@linkplain #appendTiming timing SEI unit} before the access unit's other NAL units, codes
 * the access unit within those bits, then calls {@link #appendFiller} and {@link #end}. Times are exact: a whole
 * number of units of {@code 1 / (90000 * time_scale)} seconds plus a fraction of a unit in steps of
 * {@code 1 / rate}.
 *
 * <p>Instances are not thread-safe.
 */
final class HrdModel {
    /**
     * The length in bits of {@code nal_initial_cpb_removal_delay} and its offset.
     */
    static final int INITIAL_DELAY_BITS = 24;

    /**
     * The length in bits of {@code au_cpb_removal_delay_minus1}.
     */
    static final int REMOVAL_DELAY_BITS = 24;

    /**
     * The length in bits of {@code pic_dpb_output_delay}.
     */
    static final int OUTPUT_DELAY_BITS = 24;

    /**
     * The share of the buffer that has arrived when the first access unit is removed.
     */
    private static final double INITIAL_FULLNESS = 0.9;

    /**
     * The SEI {@code payloadType} of a buffering period.
     */
    private static final int SEI_BUFFERING_PERIOD = 0;

    /**
     * The frequency of the clock of the initial removal delays.
     */
    private static final long CLOCK = 90_000;

    /**
     * The payload of an access unit delimiter that allows every slice type: {@code pic_type} 2 and the trailing
     * bits.
     */
    private static final byte[] DELIMITER = {(byte) 0x50};

    /**
     * The bytes a filler data NAL unit takes besides its {@code 0xFF} bytes: start code or length prefix, header
     * and trailing byte.
     */
    private static final int FILLER_OVERHEAD = 7;

    /**
     * The delivery rate in bits per second.
     */
    private final long rate;

    /**
     * The most bits a constant bitrate buffer holds: its size, or less when its duration on the 90 kHz clock rounds
     * down.
     */
    private final long capacity;

    /**
     * Whether the delivery is constant ({@code cbr_flag}).
     */
    private final boolean cbr;

    /**
     * Whether the picture timing carries the {@code pic_struct} of field pictures.
     */
    private final boolean fields;

    /**
     * The {@code time_scale}.
     */
    private final long timeScale;

    /**
     * A time unit's reciprocal, {@code 90000 * time_scale} units per second.
     */
    private final long unitsPerSecond;

    /**
     * A clock tick in time units.
     */
    private final long tick;

    /**
     * The buffer's duration on the 90 kHz clock, rounded down: the largest initial removal delay.
     */
    private final long maxDelay;

    /**
     * The initial removal delay of the first access unit on the 90 kHz clock.
     */
    private final long firstDelay;

    /**
     * The number of access units begun.
     */
    private long units;

    /**
     * The removal time of the current access unit in clock ticks after the first one's.
     */
    private long ticks;

    /**
     * The removal time, in clock ticks after the first one's, of the access unit that starts the current
     * buffering period.
     */
    private long periodTicks;

    /**
     * The clock ticks from the removal of the access unit that starts the most recent buffering period of a
     * preceding access unit to the current one's removal, {@code au_cpb_removal_delay_minus1 + 1}.
     */
    private long removalDelay;

    /**
     * Whether the current access unit starts a buffering period.
     */
    private boolean period;

    /**
     * The {@code nal_initial_cpb_removal_delay} of the current access unit when it starts a buffering period.
     */
    private long periodDelay;

    /**
     * The removal time of the current access unit in time units.
     */
    private long removal;

    /**
     * The time the current access unit starts to arrive: whole time units and a fraction in {@code 1 / rate}
     * steps.
     */
    private long startWhole;

    private long startFraction;

    /**
     * The time the last bit of the previous access unit arrived: whole time units and fraction.
     */
    private long endWhole;

    private long endFraction;

    private final MsbBitWriter message = new MsbBitWriter(16);

    private final MsbBitWriter sei = new MsbBitWriter(32);

    /**
     * The payload of the filler data NAL units: {@code 0xFF} bytes and the trailing byte.
     */
    private byte[] filler = new byte[256];

    /**
     * Constructs the model of a stream.
     *
     * @param s the settings, whose stream signals the decoder
     * @throws IllegalArgumentException if the buffer lasts less than two picture periods, or longer than the
     * initial removal delay can signal
     */
    HrdModel(EncoderSettings s) {
        this.rate = s.maxBitrate;
        var cpbSize = s.bufferBits;
        this.cbr = s.rateControl == HevcRateControl.CONSTANT_BITRATE;
        this.fields = s.interlaced;
        var pictureRate = s.frameRate();
        this.timeScale = pictureRate.numerator();
        this.unitsPerSecond = Math.multiplyExact(CLOCK, timeScale);
        this.tick = Math.multiplyExact(pictureRate.denominator(), CLOCK);
        this.maxDelay = CLOCK * cpbSize / rate;
        if (maxDelay >= 1L << INITIAL_DELAY_BITS) {
            throw new IllegalArgumentException("a buffer of " + cpbSize + " bits at " + rate
                    + " bits per second lasts longer than the initial removal delay can signal");
        }
        if (maxDelay * timeScale < 2 * tick) {
            throw new IllegalArgumentException("a buffer of " + cpbSize + " bits at " + rate
                    + " bits per second lasts less than two picture periods");
        }
        this.capacity = maxDelay * rate / CLOCK;
        this.firstDelay = Math.max(1, (long) (INITIAL_FULLNESS * maxDelay));
    }

    /**
     * Writes the {@code hrd_parameters(1, 0)} of the video usability information of a stream (E.2.2): NAL HRD
     * parameters of one schedule whose rate and size are multiples of 64 and 16 with scales of 0, and a fixed
     * picture rate of one picture per clock tick.
     *
     * @param w the sequence parameter set being written
     * @param s the settings
     */
    static void writeParameters(MsbBitWriter w, EncoderSettings s) {
        // nal_hrd_parameters_present_flag 1, vcl_hrd_parameters_present_flag 0, sub_pic_hrd_params_present_flag 0,
        // bit_rate_scale and cpb_size_scale 0, then the lengths of the delays
        w.writeBit(1);
        w.writeBit(0);
        w.writeBit(0);
        w.write(0, 4);
        w.write(0, 4);
        w.write(INITIAL_DELAY_BITS - 1, 5);
        w.write(REMOVAL_DELAY_BITS - 1, 5);
        w.write(OUTPUT_DELAY_BITS - 1, 5);
        // fixed_pic_rate_general_flag 1, elemental_duration_in_tc_minus1 0, cpb_cnt_minus1 0
        w.writeBit(1);
        w.writeUe(0);
        w.writeUe(0);
        // sub_layer_hrd_parameters(0): bit_rate_value_minus1, cpb_size_value_minus1 and cbr_flag
        w.writeUe(s.maxBitrate / 64 - 1);
        w.writeUe(s.bufferBits / 16 - 1);
        w.writeBit(s.rateControl == HevcRateControl.CONSTANT_BITRATE ? 1 : 0);
    }

    /**
     * Copies the buffer's state of another model of the same stream into this one, without allocating: the state to
     * go back to when the access unit being coded is given up. The scratch buffers are no part of it.
     *
     * @param other the instance to copy
     */
    void copyFrom(HrdModel other) {
        units = other.units;
        ticks = other.ticks;
        periodTicks = other.periodTicks;
        removalDelay = other.removalDelay;
        period = other.period;
        periodDelay = other.periodDelay;
        removal = other.removal;
        startWhole = other.startWhole;
        startFraction = other.startFraction;
        endWhole = other.endWhole;
        endFraction = other.endFraction;
    }

    /**
     * Places the next access unit in time.
     *
     * @param bufferingPeriod whether the access unit starts a buffering period, as every IRAP access unit does
     * @return the most bits the access unit may take: those that arrive between the start of its arrival and its
     * removal
     */
    long begin(boolean bufferingPeriod) {
        period = bufferingPeriod || units == 0;
        if (units == 0) {
            ticks = 0;
            periodTicks = 0;
            removalDelay = 0;
            periodDelay = firstDelay;
            removal = firstDelay * timeScale;
            startWhole = 0;
            startFraction = 0;
        } else {
            ticks++;
            removal = firstDelay * timeScale + ticks * tick;
            removalDelay = ticks - periodTicks;
            if (period) {
                periodTicks = ticks;
                periodDelay = periodDelay();
            }
            if (cbr) {
                startWhole = endWhole;
                startFraction = endFraction;
            } else {
                var limit = removal - (period ? periodDelay : maxDelay) * timeScale;
                if (limit > endWhole || limit == endWhole && endFraction == 0) {
                    startWhole = limit;
                    startFraction = 0;
                } else {
                    startWhole = endWhole;
                    startFraction = endFraction;
                }
            }
        }
        units++;
        return Math.max(0, bitsBetween(startWhole, startFraction, removal));
    }

    /**
     * Returns the {@code nal_initial_cpb_removal_delay} of the current access unit, which starts a buffering period
     * after the first access unit: the time from the arrival of the previous access unit's last bit to this one's
     * removal on the 90 kHz clock, rounded down, at least 1, and with {@code cbr_flag} 0 at most the buffer's
     * duration.
     *
     * @return the delay
     */
    private long periodDelay() {
        var gap = removal - endWhole;
        // the exact gap is gap - endFraction / rate units with 0 <= endFraction / rate < 1, so its quotient by
        // timeScale rounds down to floorDiv(gap, timeScale) unless gap is a multiple of timeScale
        var delay = Math.floorDiv(endFraction > 0 && Math.floorMod(gap, timeScale) == 0 ? gap - 1 : gap, timeScale);
        return Math.max(1, cbr ? delay : Math.min(maxDelay, delay));
    }

    /**
     * Returns the whole bits that arrive between a time and a later whole time.
     *
     * @param whole the earlier time's whole units
     * @param fraction the earlier time's fraction
     * @param until the later time in whole units
     * @return the bits, rounded down, or a negative number when the later time is earlier
     */
    private long bitsBetween(long whole, long fraction, long until) {
        try {
            return Math.floorDiv(Math.multiplyExact(until - whole, rate) - fraction, unitsPerSecond);
        } catch (ArithmeticException overflow) {
            return BigInteger.valueOf(until - whole).multiply(BigInteger.valueOf(rate))
                    .subtract(BigInteger.valueOf(fraction)).divide(BigInteger.valueOf(unitsPerSecond)).longValue();
        }
    }

    /**
     * Appends the SEI NAL unit of the current access unit's buffering period, when it starts one, and picture
     * timing.
     *
     * @param nal the access unit being assembled, before its other SEI NAL units
     * @param outputTicks the {@code pic_dpb_output_delay}, the clock ticks from the access unit's removal to its
     * output, from 0 to {@code 2^24 - 1}
     * @param picStruct the {@code pic_struct} of a field picture of interlaced input, ignored for frames
     */
    void appendTiming(NalWriter nal, int outputTicks, int picStruct) {
        sei.reset();
        if (period) {
            // bp_seq_parameter_set_id 0, irap_cpb_params_present_flag 0, concatenation_flag 0,
            // au_cpb_removal_delay_delta_minus1 0, then the initial delay and offset of the schedule
            message.reset();
            message.writeUe(0);
            message.writeBit(0);
            message.writeBit(0);
            message.write(0, REMOVAL_DELAY_BITS);
            message.writeLong(periodDelay, INITIAL_DELAY_BITS);
            message.writeLong(cbr ? 0 : maxDelay - periodDelay, INITIAL_DELAY_BITS);
            ParameterSets.message(sei, SEI_BUFFERING_PERIOD, ParameterSets.align(message));
        }
        message.reset();
        if (fields) {
            // pic_struct, source_scan_type 0 (interlaced) and duplicate_flag 0
            message.write(picStruct, 4);
            message.write(0, 2);
            message.writeBit(0);
        }
        // the first access unit's removal delay is ignored (C.3.2) and written as 0
        message.writeLong(Math.max(0, removalDelay - 1) & ((1L << REMOVAL_DELAY_BITS) - 1), REMOVAL_DELAY_BITS);
        message.writeLong(outputTicks, OUTPUT_DELAY_BITS);
        ParameterSets.message(sei, ParameterSets.SEI_PICTURE_TIMING, ParameterSets.align(message));
        sei.writeTrailingBits();
        nal.append(HevcNal.PREFIX_SEI, 0, sei.array(), 0, sei.size());
    }

    /**
     * Appends the access unit delimiter every access unit starts with.
     *
     * @param nal the access unit being assembled, empty
     */
    void appendDelimiter(NalWriter nal) {
        nal.append(HevcNal.AUD, 0, DELIMITER);
    }

    /**
     * Appends to a constant bitrate access unit the filler data that keeps the buffer within its capacity until
     * the next removal, and returns the counted bits of the access unit.
     *
     * @param nal the access unit being assembled, complete apart from the filler
     * @return the counted bits of the access unit, filler included
     */
    long appendFiller(NalWriter nal) {
        var bits = 8L * nal.size();
        if (!cbr) {
            return bits;
        }
        // just before the next removal the buffer holds the bits that arrived since this access unit started to
        // arrive, less this access unit's own; one more bit covers the rounding down
        var arriving = bitsBetween(startWhole, startFraction, removal + tick) + 1;
        var excess = arriving - bits - capacity;
        if (excess <= 0) {
            return bits;
        }
        var payload = (int) Math.max(0, Math.ceilDiv(excess, 8) - FILLER_OVERHEAD);
        if (filler.length < payload + 1) {
            filler = new byte[Math.max(payload + 1, 2 * filler.length)];
        }
        Arrays.fill(filler, 0, payload, (byte) 0xFF);
        filler[payload] = (byte) 0x80;
        nal.append(HevcNal.FD, 0, filler, 0, payload + 1);
        return 8L * nal.size();
    }

    /**
     * Ends the current access unit.
     *
     * @param bits the counted bits of the access unit, filler included
     */
    void end(long bits) {
        // the last bit arrives bits / rate seconds after the first: bits * unitsPerSecond / rate units
        try {
            var elapsed = Math.addExact(Math.multiplyExact(bits, unitsPerSecond), startFraction);
            endWhole = startWhole + elapsed / rate;
            endFraction = elapsed % rate;
        } catch (ArithmeticException overflow) {
            var parts = BigInteger.valueOf(bits).multiply(BigInteger.valueOf(unitsPerSecond))
                    .add(BigInteger.valueOf(startFraction)).divideAndRemainder(BigInteger.valueOf(rate));
            endWhole = startWhole + parts[0].longValueExact();
            endFraction = parts[1].longValue();
        }
    }
}

package com.github.auties00.smalt.video.hevc.encoder;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/**
 * An independent model of the NAL hypothetical reference decoder of ITU-T H.265 Annex C, written from the
 * specification for the tests: it parses the HRD parameters of the sequence parameter set (E.2.2) and the buffering
 * period and picture timing SEI messages of every access unit (D.2.2, D.2.3), and checks the stream against the coded
 * picture buffer with exact rational arithmetic (C.2 arrival and C.3.3 removal timing, C.4 conformance: no
 * underflow, no overflow, the bounds of each initial removal delay) and the output timing (C.5.2: output after
 * removal, in output order one picture period apart, as {@code fixed_pic_rate_general_flag} requires).
 *
 * <p>Access units are delimited as 7.4.2.4.4 describes: a picture starts with a slice segment whose
 * {@code first_slice_segment_in_pic_flag} is 1, together with the delimiter, parameter set and prefix SEI NAL units
 * right before it; filler data and suffix SEI NAL units stay with the access unit they follow. The bits of an access
 * unit are the bytes of its NAL units and their start codes (a length prefix counts as a four-byte start code).
 */
final class HevcHrdVerifier {
    private HevcHrdVerifier() {
        throw new AssertionError();
    }

    /** Signals that a stream breaks the hypothetical reference decoder it signals. */
    static final class Violation extends AssertionError {
        Violation(String message) {
            super(message);
        }
    }

    /** The values of the stream's HRD parameters and the results of the check. */
    record Report(long bitRate, long cpbSize, boolean cbr, boolean fixedPictureRate, int accessUnits, long totalBits,
                  int fillerUnits, long fillerBytes, List<Long> removalDelays, List<Long> outputDelays,
                  List<Long> initialDelays, Fraction lastRemoval, Fraction maxFullness, Fraction minHeadroom) {
        /** {@return the bits per second the stream carries up to the last removal} */
        double averageRate() {
            return totalBits / lastRemoval.toDouble();
        }
    }

    /** An exact rational number. */
    record Fraction(BigInteger numerator, BigInteger denominator) implements Comparable<Fraction> {
        static final Fraction ZERO = of(0, 1);

        Fraction {
            if (denominator.signum() < 0) {
                numerator = numerator.negate();
                denominator = denominator.negate();
            }
            var gcd = numerator.gcd(denominator);
            if (gcd.signum() != 0 && !gcd.equals(BigInteger.ONE)) {
                numerator = numerator.divide(gcd);
                denominator = denominator.divide(gcd);
            }
        }

        static Fraction of(long numerator, long denominator) {
            return new Fraction(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
        }

        Fraction plus(Fraction other) {
            return new Fraction(numerator.multiply(other.denominator).add(other.numerator.multiply(denominator)),
                    denominator.multiply(other.denominator));
        }

        Fraction minus(Fraction other) {
            return plus(new Fraction(other.numerator.negate(), other.denominator));
        }

        Fraction times(long factor) {
            return new Fraction(numerator.multiply(BigInteger.valueOf(factor)), denominator);
        }

        BigInteger floor() {
            var parts = numerator.divideAndRemainder(denominator);
            return parts[1].signum() < 0 ? parts[0].subtract(BigInteger.ONE) : parts[0];
        }

        BigInteger ceil() {
            var floor = floor();
            return new Fraction(floor, BigInteger.ONE).equals(this) ? floor : floor.add(BigInteger.ONE);
        }

        double toDouble() {
            return numerator.doubleValue() / denominator.doubleValue();
        }

        static Fraction max(Fraction a, Fraction b) {
            return a.compareTo(b) >= 0 ? a : b;
        }

        static Fraction min(Fraction a, Fraction b) {
            return a.compareTo(b) <= 0 ? a : b;
        }

        @Override
        public int compareTo(Fraction other) {
            return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
        }

        @Override
        public String toString() {
            return numerator + "/" + denominator + " (" + toDouble() + ")";
        }
    }

    /** A NAL unit: its escaped bytes, header included, and the bytes of its start code or length prefix. */
    record Nal(byte[] data, int prefix) {
        int type() {
            return (data[0] >> 1) & 0x3F;
        }

        int temporalId() {
            return (data[1] & 7) - 1;
        }
    }

    /** Splits an Annex B byte stream into NAL units; each records its start code, zero_byte included. */
    static List<Nal> annexB(byte[] stream) {
        var units = new ArrayList<Nal>();
        var starts = new ArrayList<int[]>();
        for (var i = 0; i + 2 < stream.length; i++) {
            if (stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1) {
                var prefixStart = i > 0 && stream[i - 1] == 0 ? i - 1 : i;
                starts.add(new int[]{prefixStart, i + 3});
                i += 2;
            }
        }
        for (var k = 0; k < starts.size(); k++) {
            var begin = starts.get(k)[1];
            var end = k + 1 < starts.size() ? starts.get(k + 1)[0] : stream.length;
            units.add(new Nal(Arrays.copyOfRange(stream, begin, end), begin - starts.get(k)[0]));
        }
        return units;
    }

    /** Splits a packet of NAL units with four-byte big-endian lengths, each counted as a four-byte start code. */
    static List<Nal> lengthPrefixed(byte[] packet) {
        var units = new ArrayList<Nal>();
        var offset = 0;
        while (offset + 4 <= packet.length) {
            var length = ((packet[offset] & 0xFF) << 24) | ((packet[offset + 1] & 0xFF) << 16)
                    | ((packet[offset + 2] & 0xFF) << 8) | (packet[offset + 3] & 0xFF);
            units.add(new Nal(Arrays.copyOfRange(packet, offset + 4, offset + 4 + length), 4));
            offset += 4 + length;
        }
        return units;
    }

    /** Returns the raw byte sequence payload of a NAL unit, without its two-byte header and emulation prevention. */
    static byte[] rbsp(byte[] nal) {
        var out = new ByteArrayOutputStream(nal.length);
        var zeros = 0;
        for (var i = 2; i < nal.length; i++) {
            var value = nal[i] & 0xFF;
            if (zeros >= 2 && value == 3) {
                zeros = 0;
                continue;
            }
            out.write(value);
            zeros = value == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    /** A most significant bit first reader with Exp-Golomb codes. */
    static final class Bits {
        private final byte[] data;

        private long position;

        Bits(byte[] data) {
            this.data = data;
        }

        int bit() {
            if (position >= 8L * data.length) {
                throw new Violation("syntax runs past the end of a NAL unit");
            }
            var value = (data[(int) (position >> 3)] >> (7 - (position & 7))) & 1;
            position++;
            return value;
        }

        long bits(int count) {
            var value = 0L;
            for (var i = 0; i < count; i++) {
                value = value << 1 | bit();
            }
            return value;
        }

        long ue() {
            var zeros = 0;
            while (bit() == 0) {
                zeros++;
                if (zeros > 32) {
                    throw new Violation("invalid Exp-Golomb code");
                }
            }
            return (1L << zeros) - 1 + bits(zeros);
        }

        long se() {
            var code = ue();
            return (code & 1) != 0 ? (code + 1) / 2 : -(code / 2);
        }
    }

    /** The parts of a sequence parameter set the model needs. */
    record Sps(long numUnitsInTick, long timeScale, boolean nalHrd, boolean fixedPictureRate, long elementalDuration,
               long bitRate, long cpbSize, boolean cbr, int initialDelayLength, int removalDelayLength,
               int outputDelayLength, boolean frameFieldInfo, int maxDecPicBuffering) {
    }

    /** Skips {@code profile_tier_level(1, maxNumSubLayersMinus1)} (7.3.3). */
    private static void skipProfileTierLevel(Bits bits, int subLayers) {
        bits.bits(8);
        bits.bits(32);
        bits.bits(48);
        bits.bits(8);
        var profilePresent = new boolean[subLayers];
        var levelPresent = new boolean[subLayers];
        for (var i = 0; i < subLayers; i++) {
            profilePresent[i] = bits.bit() == 1;
            levelPresent[i] = bits.bit() == 1;
        }
        if (subLayers > 0) {
            bits.bits(2 * (8 - subLayers));
        }
        for (var i = 0; i < subLayers; i++) {
            if (profilePresent[i]) {
                bits.bits(88);
            }
            if (levelPresent[i]) {
                bits.bits(8);
            }
        }
    }

    /** Parses the parts of a sequence parameter set NAL unit up to its HRD parameters. */
    static Sps sps(byte[] nal) {
        var bits = new Bits(rbsp(nal));
        bits.bits(4);
        var subLayers = (int) bits.bits(3);
        bits.bit();
        skipProfileTierLevel(bits, subLayers);
        bits.ue();
        if (bits.ue() == 3) {
            bits.bit();
        }
        bits.ue();
        bits.ue();
        if (bits.bit() != 0) {
            bits.ue();
            bits.ue();
            bits.ue();
            bits.ue();
        }
        bits.ue();
        bits.ue();
        var log2MaxPocLsb = (int) bits.ue() + 4;
        var orderingPresent = bits.bit() == 1;
        var maxDecPicBuffering = 0;
        for (var i = orderingPresent ? 0 : subLayers; i <= subLayers; i++) {
            maxDecPicBuffering = (int) bits.ue() + 1;
            bits.ue();
            bits.ue();
        }
        for (var i = 0; i < 6; i++) {
            bits.ue();
        }
        if (bits.bit() != 0 && bits.bit() != 0) {
            skipScalingListData(bits);
        }
        bits.bit();
        bits.bit();
        if (bits.bit() != 0) {
            bits.bits(8);
            bits.ue();
            bits.ue();
            bits.bit();
        }
        skipShortTermRefPicSets(bits);
        if (bits.bit() != 0) {
            var count = (int) bits.ue();
            for (var i = 0; i < count; i++) {
                bits.bits(log2MaxPocLsb);
                bits.bit();
            }
        }
        bits.bit();
        bits.bit();
        if (bits.bit() == 0) {
            throw new Violation("no video usability information");
        }
        if (bits.bit() != 0 && bits.bits(8) == 255) {
            bits.bits(32);
        }
        if (bits.bit() != 0) {
            bits.bit();
        }
        if (bits.bit() != 0) {
            bits.bits(4);
            if (bits.bit() != 0) {
                bits.bits(24);
            }
        }
        if (bits.bit() != 0) {
            bits.ue();
            bits.ue();
        }
        bits.bit();
        bits.bit();
        var frameFieldInfo = bits.bit() == 1;
        if (bits.bit() != 0) {
            bits.ue();
            bits.ue();
            bits.ue();
            bits.ue();
        }
        if (bits.bit() == 0) {
            throw new Violation("no timing information");
        }
        var numUnitsInTick = bits.bits(32);
        var timeScale = bits.bits(32);
        if (bits.bit() != 0) {
            bits.ue();
        }
        if (bits.bit() == 0) {
            return new Sps(numUnitsInTick, timeScale, false, false, 0, 0, 0, false, 0, 0, 0, frameFieldInfo,
                    maxDecPicBuffering);
        }
        var nalHrd = bits.bit() == 1;
        var vclHrd = bits.bit() == 1;
        var rateScale = 0;
        var sizeScale = 0;
        var initialLength = 24;
        var removalLength = 24;
        var outputLength = 24;
        if (nalHrd || vclHrd) {
            if (bits.bit() != 0) {
                throw new Violation("the model does not check decoding units");
            }
            rateScale = (int) bits.bits(4);
            sizeScale = (int) bits.bits(4);
            initialLength = (int) bits.bits(5) + 1;
            removalLength = (int) bits.bits(5) + 1;
            outputLength = (int) bits.bits(5) + 1;
        }
        var fixed = false;
        var elemental = 0L;
        long bitRate = 0;
        long cpbSize = 0;
        var cbr = false;
        for (var i = 0; i <= subLayers; i++) {
            var general = bits.bit() == 1;
            var withinCvs = general || bits.bit() == 1;
            var lowDelay = false;
            var duration = 0L;
            if (withinCvs) {
                duration = bits.ue() + 1;
            } else {
                lowDelay = bits.bit() == 1;
            }
            if (lowDelay) {
                throw new Violation("low_delay_hrd_flag is set");
            }
            var count = (int) bits.ue() + 1;
            for (var pass = 0; pass < (nalHrd ? 1 : 0) + (vclHrd ? 1 : 0); pass++) {
                for (var k = 0; k < count; k++) {
                    var rate = (bits.ue() + 1) << (6 + rateScale);
                    var size = (bits.ue() + 1) << (4 + sizeScale);
                    var flag = bits.bit() == 1;
                    if (pass == 0 && nalHrd && k == 0 && i == subLayers) {
                        bitRate = rate;
                        cpbSize = size;
                        cbr = flag;
                    }
                }
            }
            if (i == subLayers) {
                fixed = withinCvs;
                elemental = duration;
            }
        }
        return new Sps(numUnitsInTick, timeScale, nalHrd, fixed, elemental, bitRate, cpbSize, cbr, initialLength,
                removalLength, outputLength, frameFieldInfo, maxDecPicBuffering);
    }

    /** Skips {@code scaling_list_data()} (7.3.4). */
    private static void skipScalingListData(Bits bits) {
        for (var sizeId = 0; sizeId < 4; sizeId++) {
            for (var matrixId = 0; matrixId < 6; matrixId += sizeId == 3 ? 3 : 1) {
                if (bits.bit() == 0) {
                    bits.ue();
                    continue;
                }
                if (sizeId > 1) {
                    bits.se();
                }
                for (var i = 0; i < Math.min(64, 1 << (4 + (sizeId << 1))); i++) {
                    bits.se();
                }
            }
        }
    }

    /** Skips the short-term reference picture sets of a sequence parameter set (7.3.7). */
    private static void skipShortTermRefPicSets(Bits bits) {
        var count = (int) bits.ue();
        var deltaPocs = new int[count];
        for (var i = 0; i < count; i++) {
            if (i != 0 && bits.bit() == 1) {
                // inter_ref_pic_set_prediction_flag: the set is predicted from the previous one
                bits.bit();
                bits.ue();
                var entries = 0;
                for (var j = 0; j <= deltaPocs[i - 1]; j++) {
                    var used = bits.bit() == 1;
                    if (used || bits.bit() == 1) {
                        entries++;
                    }
                }
                deltaPocs[i] = entries;
            } else {
                var negative = (int) bits.ue();
                var positive = (int) bits.ue();
                for (var j = 0; j < negative + positive; j++) {
                    bits.ue();
                    bits.bit();
                }
                deltaPocs[i] = negative + positive;
            }
        }
    }

    /** The timing values and size of one access unit. */
    private static final class Unit {
        long bits;
        boolean bufferingPeriod;
        boolean concatenation;
        long initialDelay;
        long initialOffset;
        boolean timing;
        long removalDelay;
        long outputDelay;
        long display = -1;
        Fraction removal;
        Fraction start;
        Fraction end;
    }

    /**
     * Checks a stream.
     *
     * @param nals the NAL units of the stream in decoding order
     * @param display the output index of the picture of each NAL unit, or -1 when unknown
     * @param spsNal the sequence parameter set NAL unit, or null to take it from the stream
     * @return the report
     * @throws Violation if the stream breaks the decoder
     */
    static Report verify(List<Nal> nals, List<Long> display, byte[] spsNal) {
        Sps sps = spsNal == null ? null : sps(spsNal);
        var units = new ArrayList<Unit>();
        Unit current = null;
        var pending = new ArrayList<Integer>();
        var fillerUnits = 0;
        var fillerBytes = 0L;
        for (var i = 0; i < nals.size(); i++) {
            var nal = nals.get(i);
            var type = nal.type();
            if (type == 33 && sps == null) {
                sps = sps(nal.data());
            }
            if (type < 32) {
                var firstSlice = (rbsp(nal.data())[0] & 0x80) != 0;
                if (current == null || firstSlice) {
                    current = new Unit();
                    units.add(current);
                }
                for (var k : pending) {
                    add(current, nals.get(k), sps, display.get(k));
                }
                pending.clear();
                add(current, nal, sps, display.get(i));
            } else if (type == 38 || type == 40 || type == 36 || type == 37) {
                if (current == null) {
                    throw new Violation("NAL unit " + i + " of type " + type + " precedes the first picture");
                }
                if (type == 38) {
                    fillerUnits++;
                    fillerBytes += nal.data().length;
                }
                add(current, nal, sps, display.get(i));
            } else {
                pending.add(i);
            }
        }
        if (!pending.isEmpty()) {
            throw new Violation(pending.size() + " NAL units follow the last picture");
        }
        if (sps == null || !sps.nalHrd()) {
            throw new Violation("the stream signals no NAL HRD");
        }
        return check(units, sps, fillerUnits, fillerBytes);
    }

    private static void add(Unit unit, Nal nal, Sps sps, long display) {
        unit.bits += 8L * (nal.data().length + nal.prefix());
        if (display >= 0) {
            unit.display = display;
        }
        if (nal.type() != 39) {
            return;
        }
        if (sps == null) {
            throw new Violation("an SEI NAL unit precedes the sequence parameter set");
        }
        var payload = rbsp(nal.data());
        var offset = 0;
        while (offset < payload.length && !(offset == payload.length - 1 && (payload[offset] & 0xFF) == 0x80)) {
            var type = 0;
            while ((payload[offset] & 0xFF) == 255) {
                type += 255;
                offset++;
            }
            type += payload[offset++] & 0xFF;
            var size = 0;
            while ((payload[offset] & 0xFF) == 255) {
                size += 255;
                offset++;
            }
            size += payload[offset++] & 0xFF;
            var bits = new Bits(Arrays.copyOfRange(payload, offset, offset + size));
            if (type == 0) {
                if (unit.bufferingPeriod) {
                    throw new Violation("two buffering period messages in one access unit");
                }
                bits.ue();
                // irap_cpb_params_present_flag: the offsets apply only to streams whose leading pictures are
                // skipped (C.3.3), never to the streams under test
                var irapParameters = bits.bit() == 1;
                if (irapParameters) {
                    bits.bits(sps.removalDelayLength());
                    bits.bits(sps.outputDelayLength());
                }
                unit.concatenation = bits.bit() == 1;
                bits.bits(sps.removalDelayLength());
                unit.bufferingPeriod = true;
                unit.initialDelay = bits.bits(sps.initialDelayLength());
                unit.initialOffset = bits.bits(sps.initialDelayLength());
            } else if (type == 1) {
                if (unit.timing) {
                    throw new Violation("two picture timing messages in one access unit");
                }
                unit.timing = true;
                if (sps.frameFieldInfo()) {
                    bits.bits(7);
                }
                unit.removalDelay = bits.bits(sps.removalDelayLength()) + 1;
                unit.outputDelay = bits.bits(sps.outputDelayLength());
            }
            offset += size;
        }
    }

    private static Report check(List<Unit> units, Sps sps, int fillerUnits, long fillerBytes) {
        var rate = sps.bitRate();
        var size = sps.cpbSize();
        var tick = Fraction.of(sps.numUnitsInTick(), sps.timeScale());
        var maxInitial = Fraction.of(90_000 * size, rate);
        Fraction periodRemoval = null;
        Unit periodUnit = null;
        var previousEnd = Fraction.ZERO;
        var total = 0L;
        var removalDelays = new ArrayList<Long>();
        var outputDelays = new ArrayList<Long>();
        var initialDelays = new ArrayList<Long>();
        Fraction minHeadroom = null;
        for (var n = 0; n < units.size(); n++) {
            var unit = units.get(n);
            if (!unit.timing) {
                throw new Violation("access unit " + n + " has no picture timing message");
            }
            if (n == 0 && !unit.bufferingPeriod) {
                throw new Violation("the first access unit has no buffering period message");
            }
            if (unit.concatenation) {
                throw new Violation("access unit " + n + " sets concatenation_flag");
            }
            removalDelays.add(unit.removalDelay);
            outputDelays.add(unit.outputDelay);
            if (unit.bufferingPeriod) {
                initialDelays.add(unit.initialDelay);
                if (unit.initialDelay == 0 || Fraction.of(unit.initialDelay, 1).compareTo(maxInitial) > 0) {
                    throw new Violation("access unit " + n + ": nal_initial_cpb_removal_delay " + unit.initialDelay
                            + " outside (0, 90000 * CpbSize / BitRate = " + maxInitial + "]");
                }
                if (!sps.cbr() && Fraction.of(unit.initialDelay + unit.initialOffset, 1).compareTo(maxInitial) > 0) {
                    throw new Violation("access unit " + n + ": the initial delay and offset exceed the buffer");
                }
            }
            if (n == 0) {
                // C.3.3: the first access unit is removed after its initial removal delay
                unit.removal = Fraction.of(unit.initialDelay, 90_000);
                periodRemoval = unit.removal;
                periodUnit = unit;
                unit.start = Fraction.ZERO;
            } else {
                // AuNominalRemovalTime: the removal of the first access unit of the current or, for an access unit
                // that starts a buffering period, the previous buffering period plus ClockTick * AuCpbRemovalDelayVal
                unit.removal = periodRemoval.plus(tick.times(unit.removalDelay));
                if (unit.bufferingPeriod) {
                    periodRemoval = unit.removal;
                    periodUnit = unit;
                }
                if (sps.cbr()) {
                    unit.start = previousEnd;
                } else {
                    var lead = unit.bufferingPeriod ? unit.initialDelay
                            : periodUnit.initialDelay + periodUnit.initialOffset;
                    unit.start = Fraction.max(previousEnd, unit.removal.minus(Fraction.of(lead, 90_000)));
                }
                if (unit.bufferingPeriod) {
                    // C.4: the initial removal delay of a later buffering period matches the time between the final
                    // arrival of the previous access unit and this removal
                    var gap = unit.removal.minus(previousEnd).times(90_000);
                    var delay = BigInteger.valueOf(unit.initialDelay);
                    if (delay.compareTo(gap.ceil()) > 0 || sps.cbr() && delay.compareTo(gap.floor()) < 0) {
                        throw new Violation("access unit " + n + ": nal_initial_cpb_removal_delay " + unit.initialDelay
                                + " for a gap of " + gap + " clock periods");
                    }
                }
                if (unit.removal.compareTo(units.get(n - 1).removal) <= 0) {
                    throw new Violation("access unit " + n + " is not removed after the previous one");
                }
            }
            unit.end = unit.start.plus(Fraction.of(unit.bits, rate));
            if (unit.end.compareTo(unit.removal) > 0) {
                throw new Violation("access unit " + n + " of " + unit.bits + " bits underflows the buffer: its last "
                        + "bit arrives at " + unit.end + ", after its removal at " + unit.removal);
            }
            var headroom = unit.removal.minus(unit.end);
            minHeadroom = minHeadroom == null ? headroom : Fraction.min(minHeadroom, headroom);
            previousEnd = unit.end;
            total += unit.bits;
        }
        var maxFullness = Fraction.ZERO;
        for (var n = 0; n < units.size(); n++) {
            var removal = units.get(n).removal;
            var fullness = Fraction.ZERO;
            for (var m = n; m < units.size() && units.get(m).start.compareTo(removal) < 0; m++) {
                var arrived = Fraction.min(removal.minus(units.get(m).start).times(rate),
                        Fraction.of(units.get(m).bits, 1));
                fullness = fullness.plus(arrived);
            }
            if (fullness.compareTo(Fraction.of(size, 1)) > 0) {
                throw new Violation("the buffer overflows before access unit " + n + " is removed: " + fullness
                        + " bits in a buffer of " + size);
            }
            maxFullness = Fraction.max(maxFullness, fullness);
        }
        checkOutput(units, sps, tick);
        return new Report(rate, size, sps.cbr(), sps.fixedPictureRate(), units.size(), total, fillerUnits,
                fillerBytes, removalDelays, outputDelays, initialDelays, units.getLast().removal, maxFullness,
                minHeadroom);
    }

    /**
     * Checks the output timing of the pictures of a stream whose access units carry their output index: each
     * leaves the decoded picture buffer at or after its removal, in output order, one elemental picture duration
     * after the previous picture as a fixed picture rate requires, and no more pictures wait for output than the
     * decoded picture buffer holds.
     */
    private static void checkOutput(List<Unit> units, Sps sps, Fraction tick) {
        if (units.stream().anyMatch(unit -> unit.display < 0)) {
            return;
        }
        var outputs = new TreeMap<Long, Fraction>();
        for (var n = 0; n < units.size(); n++) {
            var unit = units.get(n);
            var output = unit.removal.plus(tick.times(unit.outputDelay));
            if (outputs.put(unit.display, output) != null) {
                throw new Violation("two access units output picture " + unit.display);
            }
            var waiting = 0;
            for (var m = 0; m <= n; m++) {
                var other = units.get(m);
                if (other.removal.plus(tick.times(other.outputDelay)).compareTo(unit.removal) > 0) {
                    waiting++;
                }
            }
            if (waiting > sps.maxDecPicBuffering()) {
                throw new Violation(waiting + " pictures wait for output when access unit " + n
                        + " is removed, more than sps_max_dec_pic_buffering_minus1 + 1 = " + sps.maxDecPicBuffering());
            }
        }
        if (!sps.fixedPictureRate()) {
            return;
        }
        Fraction previous = null;
        for (var output : outputs.values()) {
            if (previous != null && !output.minus(previous).equals(tick.times(sps.elementalDuration()))) {
                throw new Violation("pictures are output " + output.minus(previous) + " s apart, not "
                        + sps.elementalDuration() + " clock ticks");
            }
            previous = output;
        }
    }
}

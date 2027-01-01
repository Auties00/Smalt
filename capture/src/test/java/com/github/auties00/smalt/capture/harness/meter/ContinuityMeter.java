package com.github.auties00.smalt.capture.harness.meter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Judges a recording of a known sound ten milliseconds at a time: where in the sound each block is from, whether both
 * channels are the right ones at the right level, and what was lost, repeated or replaced between the blocks.
 */
public final class ContinuityMeter {
    /** What a block is. */
    public enum Verdict {
        /** Both channels are the sound, at one place of it and at its level. */
        RIGHT,
        /** The sound, at another level. */
        LEVEL,
        /** The sound, with the channels exchanged. */
        SWAPPED,
        /** The sound with something else mixed in or taken out, or with one wrong channel. */
        DAMAGED,
        /** Exact or nearly exact silence. */
        SILENT,
        /** Parts from two places of the sound, or the sound and silence: the block a break falls into. */
        BROKEN,
        /** Nothing of the sound. */
        FOREIGN
    }

    /**
     * A break between two right stretches.
     *
     * @param at the frame of the recording before which it is, to a block
     * @param position the frame of the sound after which it is, to a block
     * @param lost the frames of the sound missing there, negative for frames that came again
     * @param between the frames of the recording between the two stretches: those of the block the break falls into, and
     *        what stands in place of the sound
     */
    public record Break(int at, long position, int lost, int between) {
    }

    /**
     * The judgement of a recording.
     *
     * @param first the first frame of the recording with the sound, to a block, or -1
     * @param last the frame after the last block with the sound
     * @param lag the frames the sound's position is ahead of the recording's at the first block
     * @param blocks the blocks of each verdict from the first to the last with the sound, all of them without any
     * @param breaks the breaks
     * @param worstLevel the level furthest from the sound's, in decibels
     * @param worstMatch the lowest correlation of a block that is right
     */
    public record Report(int first, int last, long lag, Map<Verdict, Integer> blocks, List<Break> breaks,
                         double worstLevel, double worstMatch) {
        /** {@return the blocks of a verdict} */
        public int count(Verdict verdict) {
            return blocks.getOrDefault(verdict, 0);
        }

        /** {@return the frames missing in all} */
        public long lost() {
            return breaks.stream().mapToLong(gap -> Math.max(0, gap.lost)).sum();
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "%s from frame %d to %d, level %+.2f dB, match %.4f, breaks %s", blocks, first,
                    last, worstLevel, worstMatch, breaks.size() <= 5 ? breaks : breaks.size() + ", first " + breaks.subList(0, 5));
        }
    }

    /** The correlation that tells a place of the sound: noise of a block's length reaches 0.25 by chance. */
    private static final double FOUND = 0.6;

    /** A level this far below the sound's is silence. */
    private static final double SILENCE = 1e-3;

    private final float[][] sound;
    private final int block;
    private final double match;
    private final double tolerance;

    /**
     * Creates a meter.
     *
     * @param sound the sound played, two channels at the rate of the recordings
     * @param rate that rate
     * @param match the correlation a right block has at least
     * @param tolerance how far the level of a right block is from the sound's at most, in decibels
     */
    public ContinuityMeter(float[][] sound, int rate, double match, double tolerance) {
        this.sound = sound;
        this.block = rate / 100;
        this.match = match;
        this.tolerance = tolerance;
    }

    /**
     * Returns a meter for a recorder whose clock takes the sound between its frames.
     *
     * @param recording a recording that recorder made
     * @return a meter of the sound at the place between its frames where the recording fits best
     */
    public ContinuityMeter aligned(float[][] recording) {
        var at = Math.max(0, recording[0].length / 2 - 4 * block);
        var length = Math.min(8 * block, recording[0].length - at);
        var lag = search(recording, at, length, 0);
        if (lag == Long.MIN_VALUE) {
            return this;
        }
        var from = (int) Math.max(0, at + lag - 64);
        var part = Arrays.copyOfRange(sound[0], from, (int) Math.min(sound[0].length, at + lag + length + 64));
        // to an eighth of a frame first, then to a sixty-fourth of the best
        var fraction = 0.0;
        for (var step : new double[]{1 / 8.0, 1 / 64.0}) {
            var middle = fraction;
            var most = -1.0;
            for (var index = -8; index <= 8; index++) {
                var tried = middle + index * step;
                var found = correlation(recording[0], at, Noise.delayed(part, tried), at + lag - from, length);
                if (found > most) {
                    most = found;
                    fraction = tried;
                }
            }
        }
        var shift = fraction;
        return new ContinuityMeter(Arrays.stream(sound).map(channel -> Noise.delayed(channel, shift)).toArray(float[][]::new),
                block * 100, match, tolerance);
    }

    /**
     * Judges a recording.
     *
     * @param recording two channels, or one for a recorder that has one, which then is the sound's first
     * @return the judgement
     */
    public Report judge(float[][] recording) {
        var blocks = recording[0].length / block;
        var verdicts = new Verdict[blocks];
        var lags = new long[blocks];
        var worstLevel = 0.0;
        var worstMatch = 1.0;
        var lag = Long.MIN_VALUE;
        for (var index = 0; index < blocks; index++) {
            var at = index * block;
            lags[index] = Long.MIN_VALUE;
            if (silent(recording, at)) {
                verdicts[index] = Verdict.SILENT;
                continue;
            }
            if (halved(recording[0], at)) {
                // the sound begins or ends here: the few frames of it would fit in more than one place
                verdicts[index] = Verdict.BROKEN;
                continue;
            }
            var here = lag != Long.MIN_VALUE && near(recording, at, lag) ? lag : search(recording, at, block, lag);
            if (here == Long.MIN_VALUE) {
                verdicts[index] = Verdict.FOREIGN;
                continue;
            }
            lag = here;
            lags[index] = here;
            var straight = lowest(recording, at, here, false);
            if (recording.length > 1 && straight < FOUND && lowest(recording, at, here, true) >= FOUND) {
                verdicts[index] = Verdict.SWAPPED;
                continue;
            }
            var level = level(recording, at, here);
            if (straight < match) {
                verdicts[index] = Verdict.DAMAGED;
                continue;
            }
            worstMatch = Math.min(worstMatch, straight);
            if (Math.abs(level) > Math.abs(worstLevel)) {
                worstLevel = level;
            }
            verdicts[index] = Math.abs(level) > tolerance ? Verdict.LEVEL : Verdict.RIGHT;
        }
        return report(verdicts, lags, worstLevel, worstMatch);
    }

    /**
     * Returns whether the sound is in a recording at all, mixed with whatever else, down to a thirtieth of the recording's
     * level if it is there all the time and to a sixth of it if only for a tenth of a second.
     *
     * @param recording the recording
     * @return whether it is there; a recording with a gap, or with another sound alone, does not have it
     */
    public boolean isIn(float[][] recording) {
        if (likeness(recording[0]) > 0.03) {
            return true;
        }
        for (var at = 0; at + 10 * block <= recording[0].length; at += 5 * block) {
            if (likeness(Arrays.copyOfRange(recording[0], at, at + 10 * block)) > 0.15) {
                return true;
            }
        }
        return false;
    }

    /** Returns the correlation of a stretch with the place of the sound that is most like it. */
    private double likeness(float[] stretch) {
        var best = 0.0;
        for (var channel : sound) {
            if (stretch.length <= channel.length) {
                var products = Correlator.products(stretch, channel);
                best = Math.max(best, correlation(stretch, 0, channel, Correlator.largest(products), stretch.length));
            }
        }
        return best;
    }

    private Report report(Verdict[] verdicts, long[] lags, double worstLevel, double worstMatch) {
        var breaks = new ArrayList<Break>();
        var first = -1;
        var last = -1;
        for (var index = 0; index < verdicts.length; index++) {
            if (!placed(verdicts[index])) {
                continue;
            }
            if (first < 0) {
                first = index;
            } else if (lags[index] != lags[last] || index > last + 1) {
                var lost = (int) (lags[index] - lags[last]);
                var gone = false;
                for (var between = last + 1; between < index; between++) {
                    gone |= verdicts[between] != Verdict.DAMAGED;
                    // a break falls into the block at either end of what is between
                    if (lost != 0 && (between == last + 1 || between == index - 1) && verdicts[between] != Verdict.SILENT) {
                        verdicts[between] = Verdict.BROKEN;
                    }
                }
                // a block damaged in its place counts as damaged, not as a break
                if (lost != 0 || gone) {
                    breaks.add(new Break((last + 1) * block, (last + 1) * (long) block + lags[last], lost,
                            (index - last - 1) * block));
                }
            }
            last = index;
        }
        var counts = new EnumMap<Verdict, Integer>(Verdict.class);
        // blocks at the ends that hold the sound, but damaged, count too, except the one it begins or ends in
        var from = first;
        while (from > 0 && verdicts[from - 1] == Verdict.DAMAGED) {
            from--;
        }
        var to = last;
        while (first >= 0 && to < verdicts.length - 1 && verdicts[to + 1] == Verdict.DAMAGED) {
            to++;
        }
        from += from < first ? 1 : 0;
        to -= to > last ? 1 : 0;
        // a recording without one right block is counted whole
        for (var index = Math.max(0, from); index <= (first < 0 ? verdicts.length - 1 : to); index++) {
            counts.merge(verdicts[index], 1, Integer::sum);
        }
        return new Report(first < 0 ? -1 : first * block, (last + 1) * block, first < 0 ? 0 : lags[first], counts, breaks,
                worstLevel, worstMatch);
    }

    private static boolean placed(Verdict verdict) {
        return verdict == Verdict.RIGHT || verdict == Verdict.LEVEL || verdict == Verdict.SWAPPED;
    }

    /** Returns whether one half of a block has less than a hundredth of the energy of the other. */
    private boolean halved(float[] channel, int at) {
        var halves = new double[2];
        for (var frame = 0; frame < block; frame++) {
            halves[2 * frame / block] += channel[at + frame] * (double) channel[at + frame];
        }
        return Math.min(halves[0], halves[1]) < Math.max(halves[0], halves[1]) / 100;
    }

    private boolean silent(float[][] recording, int at) {
        var energy = 0.0;
        for (var channel : recording) {
            for (var frame = at; frame < at + block; frame++) {
                energy += channel[frame] * (double) channel[frame];
            }
        }
        var own = 0.0;
        for (var frame = 0; frame < block; frame++) {
            own += sound[0][sound[0].length / 2 + frame] * (double) sound[0][sound[0].length / 2 + frame];
        }
        return energy / recording.length < own * SILENCE * SILENCE;
    }

    /** Returns whether a block has the sound at a place, be it damaged or exchanged. */
    private boolean near(float[][] recording, int at, long lag) {
        return correlation(recording[0], at, sound[0], at + lag, block) >= FOUND
               || correlation(recording[0], at, sound[1], at + lag, block) >= FOUND;
    }

    /** Returns the lower of the channels' correlations, with the channels in place or exchanged. */
    private double lowest(float[][] recording, int at, long lag, boolean exchanged) {
        var lowest = 1.0;
        for (var channel = 0; channel < recording.length; channel++) {
            lowest = Math.min(lowest, correlation(recording[channel], at, sound[exchanged ? 1 - channel : channel], at + lag, block));
        }
        return lowest;
    }

    /** Returns the level of the channel furthest from the sound's, in decibels. */
    private double level(float[][] recording, int at, long lag) {
        var furthest = 0.0;
        for (var channel = 0; channel < recording.length; channel++) {
            var product = 0.0;
            var energy = 0.0;
            for (var frame = 0; frame < block; frame++) {
                var position = at + lag + frame;
                var own = position < 0 || position >= sound[channel].length ? 0 : sound[channel][(int) position];
                product += recording[channel][at + frame] * (double) own;
                energy += own * (double) own;
            }
            var level = 20 * StrictMath.log10(Math.max(1e-9, product / energy));
            furthest = Math.abs(level) > Math.abs(furthest) ? level : furthest;
        }
        return furthest;
    }

    /** Finds the place of a stretch in either channel of the sound; near the last place first. */
    private long search(float[][] recording, int at, int length, long near) {
        if (near != Long.MIN_VALUE) {
            for (var step = 1; step <= 2 * block; step++) {
                for (var lag : new long[]{near + step, near - step}) {
                    if (correlation(recording[0], at, sound[0], at + lag, length) >= Math.max(FOUND, match)) {
                        return lag;
                    }
                }
            }
        }
        var best = Long.MIN_VALUE;
        var most = FOUND;
        for (var channel : sound) {
            var products = Correlator.products(Arrays.copyOfRange(recording[0], at, at + length), channel);
            var candidate = Correlator.largest(products);
            var found = correlation(recording[0], at, channel, candidate, length);
            if (found > most) {
                most = found;
                best = candidate - at;
            }
        }
        return best;
    }

    private static double correlation(float[] first, int at, float[] second, long position, int length) {
        if (position < 0 || position + length > second.length) {
            return 0;
        }
        var product = 0.0;
        var energy = 0.0;
        var other = 0.0;
        for (var frame = 0; frame < length; frame++) {
            var a = first[at + frame];
            var b = second[(int) position + frame];
            product += a * (double) b;
            energy += a * (double) a;
            other += b * (double) b;
        }
        return energy == 0 || other == 0 ? 0 : product / Math.sqrt(energy * other);
    }
}

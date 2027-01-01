package com.github.auties00.smalt.testkit.harness;

import java.util.List;

/**
 * A signal that tells a channel, a delay and a loss apart, and the rules that hold a decode of it to it.
 *
 * <p>Every channel sweeps over its own band of low tones, which every codec keeps, so a channel in the place of another
 * does not correlate with it, and a delay of a sample moves the peak of the correlation by a sample.
 */
public final class Sounds {
    /**
     * The least signal to noise ratio of a lossy decode, in dB. A swapped or silent channel gives 0 dB or less,
     * whatever the codec, and no codec here codes a lone low tone with an error of half its power.
     */
    private static final double RECOGNIZED = 3;

    /** The step of a speech codec, whose filters move the phase of a tone by up to half a millisecond at 16 kHz. */
    public static final double SPEECH = -8;

    /** The largest delay looked for, in samples: over the 3553 of HE-AAC decoded without its delay. */
    private static final int REACH = 5000;

    /**
     * The most samples that are looked for, an eighth of a second at 96 kHz: long enough for the sweep to be told
     * apart.
     */
    private static final int BLOCK = 12_000;

    private Sounds() {
        throw new AssertionError();
    }

    /**
     * Returns the signal.
     *
     * @param speakers ffmpeg's names of the speakers of the channels
     * @param rate the sample rate
     * @param frames the samples of each channel
     * @param bits the depth of the grid the samples lie on, from 8 to 32
     * @return the samples as integers of that depth, by channel
     */
    public static int[][] sweeps(List<String> speakers, int rate, int frames, int bits) {
        var planes = new int[speakers.size()][frames];
        var scale = Math.scalb(1.0, bits - 1);
        for (var channel = 0; channel < planes.length; channel++) {
            // an effects channel is coded up to 120 Hz only
            var low = speakers.get(channel).startsWith("LFE");
            var from = low ? 40.0 : 210.0 + 70 * channel;
            var slope = low ? 20.0 : 45.0;
            for (var index = 0; index < frames; index++) {
                var time = (double) index / rate;
                // the sweep starts again every second, so that a long signal stays in its band
                var phase = 2 * Math.PI * (from + slope * (time % 1)) * (time % 1);
                planes[channel][index] = (int) Math.clamp(Math.round(0.4 * Math.sin(phase) * scale), -(long) scale,
                        (long) scale - 1);
            }
        }
        return planes;
    }

    /** {@return integer samples as fractions of full scale} */
    public static double[][] scaled(int[][] planes, int bits) {
        var scaled = new double[planes.length][planes[0].length];
        for (var channel = 0; channel < planes.length; channel++) {
            for (var index = 0; index < scaled[channel].length; index++) {
                scaled[channel][index] = Math.scalb((double) planes[channel][index], 1 - bits);
            }
        }
        return scaled;
    }

    /**
     * States the rules of a decode: as many samples as were written ({@code length}), the right signal in every channel
     * ({@code channel}), at its place without looking for it ({@code aligned}), up to the end ({@code tail}), and, when
     * nothing may be lost, every sample equal ({@code exact}).
     *
     * @param run the run
     * @param written what was written, by channel
     * @param names the speakers of the written channels
     * @param read what another tool decoded, by channel
     * @param speakers the speakers of its channels, or {@code null} when it names none
     * @param trimmed whether the format can say which samples of a codec to leave out; without it the decode is longer
     *        and later
     * @param step the largest difference of a sample of a lossless format, -1 for a lossy one, {@link #SPEECH} for AMR
     */
    public static void state(CaseRun run, double[][] written, List<String> names, double[][] read,
                             List<String> speakers, boolean trimmed, double step) {
        var frames = written[0].length;
        run.measure("decoded", read[0].length);
        if (trimmed) {
            run.expect("length", read[0].length == frames, "written " + frames + " samples, decoded "
                    + read[0].length);
        } else {
            run.expect("length", read[0].length >= frames, "written " + frames + " samples, decoded only "
                    + read[0].length);
        }
        var largest = 0.0;
        for (var channel = 0; channel < written.length; channel++) {
            var other = speakers == null ? channel : speakers.indexOf(names.get(channel));
            if (other < 0 || other >= read.length) {
                run.expect("channel", false, names.get(channel) + " is not among " + speakers);
                return;
            }
            for (var index = 0; index < Math.min(frames, read[other].length); index++) {
                largest = Math.max(largest, Math.abs(written[channel][index] - read[other][index]));
            }
            if (step >= 0 || frames < BLOCK / 2) {
                // every sample is compared, or there are too few to look for
                continue;
            }
            var lag = 0;
            if (!names.get(channel).startsWith("LFE")) {
                lag = lag(written[channel], read[other]);
            } else if (!trimmed) {
                // the peak of a tone of 50 Hz is too flat to tell a sample from its neighbors: as late as the first
                lag = lag(written[0], read[Math.max(0, speakers == null ? 0 : speakers.indexOf(names.getFirst()))]);
            }
            if (channel == 0) {
                run.measure("lag", lag);
            }
            if (trimmed) {
                // a lossy codec moves the phase of a tone a little: a sample at most
                run.expect("aligned", Math.abs(lag) <= (step == SPEECH ? 8 : 1), names.get(channel) + " is " + lag
                        + " samples late");
            }
            var ratio = ratio(written[channel], read[other], lag, 0, frames);
            run.expect("channel", ratio >= RECOGNIZED, names.get(channel) + " is " + ratio
                    + " dB over its difference from what was written");
            if (!trimmed) {
                // later by the priming, and all of it there
                run.expect("length", read[other].length >= frames + lag, "written " + frames + " samples, decoded "
                        + read[other].length + " with " + lag + " before them");
            }
            var tail = ratio(written[channel], read[other], lag, frames - frames / 10, frames);
            run.expect("tail", tail >= RECOGNIZED, "the last tenth of " + names.get(channel) + " is " + tail
                    + " dB over its difference");
        }
        if (step >= 0) {
            run.expect("exact", largest <= step, "a sample is off by " + largest + ", more than " + step);
        }
    }

    /**
     * Returns the order a program config element lists speakers in: the front from the center outwards, the sides, the
     * back and the effects (ISO/IEC 14496-3 section 4.5.1.2), which is the order of ffmpeg's decode where it has no
     * name for the layout.
     *
     * @param speakers ffmpeg's names of the speakers
     * @return the names in the order of the elements
     */
    public static List<String> elements(List<String> speakers) {
        return List.of("FC", "FL", "FR", "TFL", "TFR", "SL", "SR", "BL", "BR", "BC", "LFE").stream().filter(
                speakers::contains).toList();
    }

    /** {@return by how many samples the read signal is late, the peak of the correlation} */
    private static int lag(double[] written, double[] read) {
        var block = Math.min(BLOCK, written.length * 3 / 4);
        var start = Math.max(0, Math.min(written.length, read.length) / 2 - block / 2);
        var best = 0;
        var highest = Double.NEGATIVE_INFINITY;
        for (var lag = -REACH; lag <= REACH; lag++) {
            var sum = 0.0;
            for (var index = Math.max(start, -lag); index < start + block && index < written.length; index++) {
                if (index + lag < read.length) {
                    sum += written[index] * read[index + lag];
                }
            }
            if (sum > highest) {
                highest = sum;
                best = lag;
            }
        }
        return best;
    }

    private static double ratio(double[] written, double[] read, int lag, int from, int to) {
        var signal = 0.0;
        var noise = 0.0;
        for (var index = from; index < to; index++) {
            var other = index + lag < 0 || index + lag >= read.length ? 0 : read[index + lag];
            signal += written[index] * written[index];
            noise += (written[index] - other) * (written[index] - other);
        }
        return noise == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(signal / noise);
    }
}

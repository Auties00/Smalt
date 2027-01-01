package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Holds the coded part of AC-3 and E-AC-3 to ffmpeg's. Every decoder draws its own noise for the coefficients that got no
 * bits (ATSC A/52 section 7.3.4), which hides an error of some 25 dB in the samples. The transform of what a decoder plays
 * gives its coefficients back, since the transform with its window is orthogonal. Where three decodings of ffmpeg with
 * different noise give the same coefficient, it was coded, and another decoder has to give it too.
 */
final class CodedBands {
    /** The coefficients of a block, and the samples from one block to the next (ATSC A/52 section 7.9). */
    private static final int BLOCK = 256;

    /** The coefficients judged together. */
    private static final int BAND = 16;

    /** What two of ffmpeg's decodings differ by where neither holds noise: the rounding of a float. */
    private static final double SAME = 1e-6;

    /** The noise allowed in a band as a share of its energy: 50 dB below it, as for the samples of the other codecs. */
    private static final double ROUNDING = 1e-5;

    /**
     * The energy allowed for each coefficient whatever its band holds, 100 dB below full scale: faint noise is now and then
     * the same three times by chance.
     */
    private static final double FLOOR = 1e-10;

    private static final double[][] TRANSFORM = transform();

    private CodedBands() {
        throw new AssertionError();
    }

    /**
     * States that the coded coefficients of a sound are those of ffmpeg, and that its noise is as strong.
     *
     * @param run the run
     * @param file the file
     * @param codec the name ffmpeg gives the format of the bare stream
     * @param samples what was played, the channels of a frame one after the other
     * @param frames the samples of a channel
     * @param channels the channels
     * @param rate the sample rate
     * @param theirs what ffmpeg plays of the file, which starts where {@code samples} does
     * @param rounded the energy that rounding the samples adds to each coefficient
     */
    static void judge(CaseRun run, Path file, String codec, float[] samples, int frames, int channels, int rate,
                      float[] theirs, double rounded) throws IOException {
        var stream = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:a:0", "-c", "copy", "-f",
                codec, "-");
        // the noise goes on where the stream before it left it: the second time the same stream gets another one
        var twice = Files.createTempFile(Scratch.directory("coded"), "twice-", "." + codec);
        float[] both;
        float[] third;
        try {
            var data = ByteBuffer.allocate(2 * stream.length).put(stream).put(stream).array();
            Files.write(twice, data);
            both = decode(run, twice, codec);
            Files.write(twice, stream);
            third = decode(run, twice, codec, "-cons_noisegen", "1");
        } finally {
            Files.deleteIfExists(twice);
        }
        var length = third.length / channels;
        run.expect("plain.stream", both.length == 2 * third.length, "ffmpeg plays " + both.length + " values of a stream"
                + " repeated and " + third.length + " of it alone");
        if (both.length != 2 * third.length) {
            return;
        }
        var stretch = Math.min(8192, Math.min(frames, theirs.length / channels));
        var skipped = PlainSound.shift(theirs, both, channels, 0, stretch, 4096);
        var second = new double[4][BLOCK];
        var bands = BLOCK / BAND;
        var signal = new double[channels][bands];
        var noise = new double[channels][bands];
        var count = new int[channels][bands];
        var coded = 0L;
        var all = 0L;
        var blocks = 0;
        var perSecond = rate / BLOCK;
        var drawn = new double[channels][2];
        var draws = new int[channels];
        for (var block = 1; (block + 2) * BLOCK <= length; block++) {
            var from = block * BLOCK - skipped;
            if (from < 0) {
                continue;
            }
            var last = from + 2 * BLOCK > frames;
            for (var channel = 0; channel < channels && !last; channel++) {
                transform(samples, from, channel, channels, second[0]);
                transform(both, block * BLOCK, channel, channels, second[1]);
                transform(both, length + block * BLOCK, channel, channels, second[2]);
                transform(third, block * BLOCK, channel, channels, second[3]);
                for (var index = 0; index < BLOCK; index++) {
                    var one = second[1][index];
                    var two = second[2][index];
                    var three = second[3][index];
                    all++;
                    if (Math.max(Math.abs(one - two), Math.max(Math.abs(one - three), Math.abs(two - three)))
                            <= SAME * Math.max(1, Math.abs(one))) {
                        var away = second[0][index] - one;
                        signal[channel][index / BAND] += one * one;
                        noise[channel][index / BAND] += away * away;
                        count[channel][index / BAND]++;
                        coded++;
                    } else {
                        drawn[channel][0] += second[0][index] * second[0][index];
                        drawn[channel][1] += (one * one + two * two + three * three) / 3;
                        draws[channel]++;
                    }
                }
            }
            blocks += last ? 0 : 1;
            if (last || blocks % perSecond == 0 || (block + 3) * BLOCK > length) {
                second(run, signal, noise, count, drawn, draws, Math.max(0, from + 2 * BLOCK - rate), rounded);
            }
            if (last) {
                break;
            }
        }
        run.measure("plain.coded", all == 0 ? 0 : (double) coded / all);
        // where nearly everything is noise nothing was held to anything
        run.expect("plain.coded", frames < 4 * BLOCK || coded >= all / 20, coded + " of " + all
                + " coefficients are the same with every noise, too few to judge by");
    }

    /** Judges what was gathered of a second, and starts the next one. */
    private static void second(CaseRun run, double[][] signal, double[][] noise, int[][] count, double[][] drawn,
                               int[] draws, int from, double rounded) {
        for (var channel = 0; channel < signal.length; channel++) {
            for (var band = 0; band < signal[channel].length; band++) {
                var energy = signal[channel][band];
                var limit = ROUNDING * energy + Math.max(BLOCK, count[channel][band]) * (FLOOR + rounded);
                run.expect("plain.bands", noise[channel][band] <= limit, "the coded coefficients " + band * BAND + " to "
                        + ((band + 1) * BAND - 1) + " of channel " + channel + " differ from ffmpeg's by "
                        + 10 * Math.log10(energy / noise[channel][band]) + " dB in the second from sample " + from);
                signal[channel][band] = 0;
                noise[channel][band] = 0;
                count[channel][band] = 0;
            }
            // the noise itself is random, its strength is not: ATSC A/52 gives its range
            var ratio = drawn[channel][0] / drawn[channel][1];
            run.expect("plain.dither", draws[channel] < 1000 || drawn[channel][1] < draws[channel] * FLOOR
                    || ratio > 0.5 && ratio < 2, "the noise in channel " + channel + " is " + ratio
                    + " times as strong as ffmpeg's in the second from sample " + from);
            drawn[channel][0] = 0;
            drawn[channel][1] = 0;
            draws[channel] = 0;
        }
    }

    private static float[] decode(CaseRun run, Path file, String codec, String... options) throws IOException {
        var arguments = new java.util.ArrayList<>(java.util.List.of("-v", "error"));
        arguments.addAll(java.util.List.of(options));
        arguments.addAll(java.util.List.of("-f", codec, "-i", file.toString(), "-f", "f32le", "-"));
        var bytes = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new))).order(
                ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        var samples = new float[bytes.remaining()];
        bytes.get(samples);
        return samples;
    }

    private static void transform(float[] samples, int from, int channel, int channels, double[] coefficients) {
        java.util.Arrays.fill(coefficients, 0);
        for (var index = 0; index < 2 * BLOCK; index++) {
            var sample = samples[(from + index) * channels + channel];
            var row = TRANSFORM[index];
            for (var coefficient = 0; coefficient < BLOCK; coefficient++) {
                coefficients[coefficient] += sample * row[coefficient];
            }
        }
    }

    /** The transform of a long block with the window of the codec, a Kaiser-Bessel derived one with alpha 5. */
    private static double[][] transform() {
        var sums = new double[BLOCK + 2];
        for (var index = 0; index <= BLOCK; index++) {
            var place = 2.0 * index / BLOCK - 1;
            sums[index + 1] = sums[index] + bessel(5 * Math.PI * Math.sqrt(1 - place * place));
        }
        var rows = new double[2 * BLOCK][BLOCK];
        for (var index = 0; index < 2 * BLOCK; index++) {
            var window = Math.sqrt(sums[Math.min(index, 2 * BLOCK - 1 - index) + 1] / sums[BLOCK + 1]);
            for (var coefficient = 0; coefficient < BLOCK; coefficient++) {
                rows[index][coefficient] = window * Math.sqrt(2.0 / BLOCK) * Math.cos(Math.PI / BLOCK * (index + 0.5
                        + BLOCK / 2.0) * (coefficient + 0.5));
            }
        }
        return rows;
    }

    /** The modified Bessel function of order zero. */
    private static double bessel(double value) {
        var term = 1.0;
        var sum = 1.0;
        for (var index = 1; term > sum * 1e-17; index++) {
            term *= value / 2 / index * (value / 2 / index);
            sum += term;
        }
        return sum;
    }
}

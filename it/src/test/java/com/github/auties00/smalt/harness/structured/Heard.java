package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Codec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * What a transcoded sound must have kept or changed, told from the played samples of both files: its rate, its channels,
 * its level, its pitch, and what a filter takes away. The limits are wide, since coders add noise of their own; an option
 * that is ignored and a sound that is lost are far outside of them.
 *
 * @param rate the sample rate
 * @param samples the samples of each channel
 */
record Heard(int rate, float[][] samples) {
    /** The samples a spectrum is taken of. */
    private static final int WINDOW = 16_384;

    static Heard of(Path file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            var samples = new float[reader.layout().channels()][1 << 16];
            var length = 0;
            for (var block = reader.read(); block != null; block = reader.read()) {
                for (var channel = 0; channel < samples.length; channel++) {
                    if (samples[channel].length < length + block.frames()) {
                        samples[channel] = Arrays.copyOf(samples[channel], 2 * (length + block.frames()));
                    }
                    System.arraycopy(block.plane(channel), 0, samples[channel], length, block.frames());
                }
                length += block.frames();
            }
            for (var channel = 0; channel < samples.length; channel++) {
                samples[channel] = Arrays.copyOf(samples[channel], length);
            }
            return new Heard(reader.sampleRate(), samples);
        }
    }

    double seconds() {
        return (double) samples[0].length / rate;
    }

    /** The mean energy of a sample. */
    private double energy() {
        var energy = 0.0;
        for (var channel : samples) {
            for (var sample : channel) {
                energy += (double) sample * sample;
            }
        }
        return energy / Math.max(1, (long) samples.length * samples[0].length);
    }

    /**
     * States what a transcoding did.
     *
     * @param run the run
     * @param before the sound of the input
     * @param after the sound of the output
     * @param codec the codec of the output
     * @param option the option that was given, as the steps name it
     * @param asked the rate that was asked for, or 0
     */
    static void state(CaseRun run, Heard before, Heard after, Codec codec, String option, int asked) {
        // a coder of few rates takes another one, which it chooses itself
        if (asked != 0 && (codec == Codec.FLAC || codec.isPcm() || codec != Codec.OPUS && Essence.rates(codec).contains(
                asked))) {
            run.expect("rate", after.rate == asked, "the rate is " + after.rate + " Hz, asked for " + asked);
        }
        var channels = option.equals("mono") ? 1 : Math.min(before.samples.length, most(codec));
        run.expect("channels", after.samples.length == channels, "the sound has " + after.samples.length
                + " channels, expected " + channels);
        var energy = before.energy();
        if (before.seconds() < 0.05 || after.samples[0].length == 0 || energy < 1e-4
                || before.samples.length > 2 && channels < before.samples.length) {
            // how loud six channels are together is judged with their mix
            return;
        }
        var level = 10 * Math.log10(after.energy() / energy + 1e-12);
        var expected = option.equals("gain") ? -6 : 0;
        // a filter takes away what it takes away, and two channels that differ are quieter together, by 3 dB or more
        var least = option.equals("high-pass-15k") ? -120 : option.equals("mono") && before.samples.length > 1 ? -10
                : option.equals("low-pass-3k") ? -8 : expected - 2;
        run.expect("level", level >= least && level <= expected + 2, "the sound is " + level + " dB louder, expected "
                + least + " to " + (expected + 2));
        if (before.samples[0].length < WINDOW || after.samples[0].length < WINDOW) {
            return;
        }
        if (option.equals("high-pass-15k")) {
            var loss = before.band(0, 5000) / Math.max(1e-15, after.band(0, 5000));
            run.expect("filter", loss > 10, "below 5 kHz only " + 10 * Math.log10(loss) + " dB are taken away");
        } else if (option.equals("low-pass-3k") && Math.min(before.rate, after.rate) >= 32_000) {
            // the noise of the sounds ffmpeg makes has a power of about 1e-5 there; a coder may have left it out before
            var loss = before.band(9000, 15_000) / Math.max(1e-15, after.band(9000, 15_000));
            run.expect("filter", before.band(9000, 15_000) < 1e-6 || loss > 10, "from 9 to 15 kHz only " + 10
                    * Math.log10(loss) + " dB are taken away");
        } else if (option.equals("pitch") || option.equals("plain")) {
            var right = before.loudest() * (option.equals("pitch") ? 1.1 : 1);
            // two tones may be as loud as each other, and a coder makes either a little louder
            var weaker = 10 * Math.log10(after.peak(0, after.rate) / Math.max(1e-15, after.peak(0.96 * right, 1.04
                    * right)));
            run.expect("pitch", weaker < 6, "the loudest tone was " + before.loudest() + " Hz and is " + after.loudest()
                    + " Hz, " + weaker + " dB louder than what is at " + right + " Hz");
        }
    }

    /** The most channels that a coder takes here. */
    private static int most(Codec codec) {
        return codec == Codec.AMR_NB || codec == Codec.AMR_WB ? 1 : codec == Codec.MP3 ? 2 : 8;
    }

    /** The highest frequency that a sound is compared to: below it every coder here keeps the shape of the wave. */
    private static final int HIGHEST = 2800;

    /** The same of the channel of the deep tones, which coders cut at 120 Hz. */
    private static final int DEEPEST = 100;

    /** The samples below which nothing of a sound is compared but its length. */
    static final int LEAST = 128;

    /** The samples of a stretch that is compared, about 11 ms. */
    private static final int SHORT = 512;

    /**
     * The samples that one level is taken of. What a coder may change of a level and of the share of the energy of a stretch
     * is some more than the most of 840 sounds, for each codec.
     */
    private static final int LONG = 16_384;

    /** How far the best place of a sound is looked for. */
    private static final int AWAY = 3000;

    /**
     * What a sound that was coded again has to be like: the start that was asked for, a level, how it is called, and whether
     * fewer samples were coded than are compared.
     */
    record Asked(double start, double gain, boolean down, boolean rate, boolean brief) {
    }

    /**
     * States that a sound that was coded with loss is the same at every moment: each channel at its place, as loud as it
     * was in every stretch, and neither shifted nor out of order. Both what Smalt plays of the result and what ffmpeg plays
     * of it are compared, up to a frequency below which all the coders keep the shape of the wave.
     *
     * @param run the run
     * @param before the sound of the input
     * @param file the output
     * @param codec its codec
     * @param asked what the transcoding was asked for
     */
    static void same(CaseRun run, Heard before, Path file, Codec codec, Asked asked) throws Exception {
        var was = asked.down && before.samples.length == 2 ? before.mixed() : before;
        var ours = of(file);
        var name = Essence.name(codec);
        // before any level is compared, and by ffprobe too: a coder of one or two channels makes as many as it can
        var channels = Math.min(asked.down ? 1 : was.samples.length, most(codec));
        var declared = Outside.channels(run, file, 0);
        run.expect("same.channels", ours.samples.length == channels && declared == channels, "Smalt plays "
                + ours.samples.length + " channels of what was coded again and ffprobe finds " + declared + ", expected "
                + channels);
        if (ours.samples.length != channels) {
            return;
        }
        if (ours.rate == was.rate) {
            same(run, "smalt", was, ours, asked, codec, 0);
        } else if (!List.of(Codec.MP3, Codec.AC3).contains(codec)) {
            // ffmpeg plays the last block of Vorbis to its end; Smalt has to end where the sound does
            var length = (was.samples[0].length - Math.round(asked.start * was.rate)) * ours.rate / (double) was.rate;
            run.expect("same.smalt-length", Math.abs(ours.samples[0].length - length) <= 2, "smalt plays "
                    + ours.samples[0].length + " samples at " + ours.rate + " Hz of what was coded again, "
                    + Math.round(length) + " were asked for");
        }
        // ffmpeg plays the delay of these that a Matroska file states, and leaves out that of Opus
        var theirs = Outside.sound(run, file, 0, channels, was.rate, List.of(Codec.AAC, Codec.MP3, Codec.AC3)
                .contains(codec) ? PlainSound.delay(file, ours.rate) : 0);
        Skip.when(theirs == null, "input:no-judge", "ffmpeg plays nothing of the result");
        var apart = new float[channels][theirs.length / channels];
        for (var index = 0; index < theirs.length; index++) {
            apart[index % apart.length][index / apart.length] = theirs[index];
        }
        if (codec == Codec.AAC && channels == 6 && was.samples.length == 6) {
            // centre, left, right, left and right behind, deep tones
            var coded = new float[][]{apart[1], apart[2], apart[0], apart[5], apart[3], apart[4]};
            var order = apart(was, coded) < apart(was, apart) / 4;
            var places = places(was, apart);
            run.expect("same.ffmpeg-order", !order && (places.size() < 6 || places.equals(List.of(0, 1, 2, 3, 4, 5))),
                    "ffmpeg plays the six channels in the order " + places + (order ? ", the one in which AAC codes them, the centre"
                    + " first" : ""));
            apart = order ? coded : apart;
        }
        var asks = was.samples[0].length - (int) Math.round(asked.start * was.rate);
        var delay = codec == Codec.OPUS ? (int) (312L * was.rate / 48_000) : 0;
        if (delay > 0 && asks + delay <= was.rate / 50 && apart[0].length > delay) {
            // ffmpeg plays the delay of a sound of one packet too, which the file states
            for (var channel = 0; channel < apart.length; channel++) {
                apart[channel] = Arrays.copyOfRange(apart[channel], delay, apart[channel].length);
            }
        }
        same(run, "ffmpeg", was, new Heard(was.rate, apart), asked, codec, ours.rate == was.rate ? 0 : ours.rate);
    }

    /** At which place each channel is, or an empty list where two are most like the same one. */
    private static List<Integer> places(Heard was, float[][] is) {
        var places = new ArrayList<Integer>();
        for (var channel : was.samples) {
            var apart = new double[is.length];
            for (var other = 0; other < apart.length; other++) {
                apart[other] = apart(new Heard(was.rate, new float[][]{channel}), new float[][]{is[other]});
            }
            var best = IntStream.range(0, apart.length).boxed().min(java.util.Comparator.comparingDouble(other -> apart[other]))
                    .orElseThrow();
            // a channel without a sound of its own is like several
            if (places.contains(best) || Arrays.stream(apart).filter(other -> other < 2 * apart[best]).count() > 1) {
                return List.of();
            }
            places.add(best);
        }
        return places;
    }

    /** How much two sounds of as many channels differ at each moment. */
    private static double apart(Heard was, float[][] is) {
        var apart = 0.0;
        for (var channel = 0; channel < is.length; channel++) {
            for (var index = 0; index < Math.min(is[channel].length, was.samples[channel].length); index++) {
                var one = was.samples[channel][index] - is[channel][index];
                apart += one * one;
            }
        }
        return apart;
    }

    private static void same(CaseRun run, String who, Heard was, Heard is, Asked asked, Codec codec, int coded) {
        var from = (int) Math.round(asked.start * was.rate);
        if (from > 0) {
            var kept = new float[was.samples.length][];
            for (var channel = 0; channel < kept.length; channel++) {
                kept[channel] = Arrays.copyOfRange(was.samples[channel], from, was.samples[channel].length);
            }
            was = new Heard(was.rate, kept);
        }
        var left = was.samples[0].length;
        var more = is.samples[0].length - left;
        // MP3 and AC-3 have whole packets, whose padding Matroska can state and Smalt leaves in; ffmpeg pads Vorbis too
        var packet = codec == Codec.MP3 ? (coded > 0 ? coded : was.rate) < 32_000 ? 576 : 1152 : codec == Codec.AC3 ? 1536
                : codec == Codec.VORBIS && who.equals("ffmpeg") ? 1024 : 0;
        var padded = coded > 0 ? (int) ((long) packet * was.rate / coded) + 1 : packet;
        // one sample more or less by the rounding of another rate and back
        var round = coded > 0 || asked.rate ? 3 : from > 0 ? 1 : 0;
        run.expect("same." + who + "-length", more >= -round && more <= padded + round, who + " plays "
                + is.samples[0].length + " samples of what was coded again, " + left + " were asked for: " + more + (codec == Codec.OPUS
                && was.rate == 48_000 && left <= 960 && is.samples[0].length == Math.min(960 - 312, left + 312)
                ? ", the delay of its one packet once more" : ""));
        // of a sound of fewer samples a file may play more, which are what the coder made up behind its end
        if (asked.brief || Math.min(left, is.samples[0].length) < LEAST) {
            run.measure("same." + who, "too short");
            return;
        }
        var mixed = was.samples.length != is.samples.length;
        if (mixed) {
            var mix = mix(was.samples.length, is.samples.length);
            was.weighed(run, who, is, mix, codec, Math.pow(10, asked.gain / 20));
            was = was.folded(mix);
        }
        // the first packets of MP3 have less to go by
        var first = packet == 576 ? 0.75 : 0.3;
        var least = Math.min(left, is.samples[0].length) <= (codec == Codec.MP3 ? 8 : 4) * SHORT;
        var changed = switch (codec) {
            case AAC -> asked.rate ? 0.03 : 0.02;
            case AC3 -> mixed || asked.rate || was.rate < 32_000 || is.samples.length > 2 ? 0.015 : 0.006;
            case VORBIS -> asked.rate || was.rate < 32_000 || is.samples.length > 2 ? 0.015 : 0.01;
            case OPUS -> 0.13;
            case MP3 -> mixed ? 0.4 : packet == 576 ? 0.2 : 0.15;
            default -> mixed ? 0.003 : round > 1 ? 0.001 : 1e-4;
        };
        var louder = switch (codec) {
            case AAC -> 0.4;
            case AC3, VORBIS -> 0.2;
            case OPUS -> least ? 1.5 : 0.6;
            case MP3 -> least ? 3 : 1;
            default -> mixed ? 0.1 : 0.05;
        };
        var worst = 0.0;
        var edge = 0.0;
        var edged = "";
        var level = 0.0;
        var hissing = 0.0;
        var where = "";
        for (var channel = 0; channel < was.samples.length; channel++) {
            // every coder keeps of the deep tones of this channel what lies below 120 Hz
            var deep = was.samples.length >= 6 && channel == 3;
            var one = low(was.samples[channel], was.rate, deep ? DEEPEST : HIGHEST);
            if (deep && energy(one, 0, one.length) < 0.01) {
                // the channel of the deep tones has none
                continue;
            }
            var other = low(is.samples[channel], was.rate, deep ? DEEPEST : HIGHEST);
            var gain = (float) Math.pow(10, asked.gain / 20);
            for (var index = 0; index < one.length; index++) {
                one[index] *= gain;
            }
            var shift = place(one, other);
            var floor = Math.max(1e-7, energy(one, 0, one.length));
            var both = Math.min(one.length, other.length);
            var part = Math.min(SHORT, both);
            for (var at = 0; at + part <= both; at = at + part < both ? Math.min(at + part, both - part) : both) {
                // the last one ends where the sound ends
                var noise = 0.0;
                for (var index = at; index < at + part; index++) {
                    noise += (one[index] - other[index]) * (one[index] - other[index]);
                }
                noise /= part * Math.max(floor, energy(one, at, part));
                if (deep) {
                    // a coder has few bits for it
                    noise *= changed / Math.max(changed, 0.05);
                }
                if (codec == Codec.MP3 && at < 2 * packet) {
                    noise *= changed / Math.max(changed, first);
                }
                if (!mixed && !asked.rate && asked.gain == 0) {
                    // what was not there, above what is compared sample by sample
                    var hiss = (above(is.samples[channel], other, at, part) - above(was.samples[channel], one, at, part))
                            / Math.max(floor, energy(one, at, part));
                    hissing = Math.max(hissing, hiss);
                }
                if (codec == Codec.AAC && was.samples.length > 2 && (at < part || at + part > both - part)) {
                    // where a sound of many channels begins or ends at once: a rule of its own (H212)
                    if (noise > edge) {
                        edge = noise;
                        edged = "channel " + channel + " from sample " + at + " on";
                    }
                    continue;
                }
                if (noise > worst) {
                    worst = noise;
                    where = "channel " + channel + " from sample " + at + " on, which lies best " + shift + " samples later";
                }
            }
            var stretch = Math.min(LONG, both);
            // in steps of an eighth, so that no loss is shared by two of them
            for (var at = 0; at + stretch <= both; at += Math.max(1, stretch / 8)) {
                var loud = energy(one, at, stretch);
                if (loud > floor / 10) {
                    level = Math.max(level, Math.abs(10 * Math.log10((energy(other, at, stretch) + 1e-12) / loud)) * (deep
                            ? louder / Math.max(louder, 1.5) : 1));
                }
            }
        }
        run.measure("same." + who + "-changed", worst);
        run.expect("same." + who, worst <= changed, "of what was coded again " + who + " plays another sound: a share of "
                + Math.round(worst * 1000) / 1000.0 + " is changed in " + where);
        run.expect("same." + who + "-edge", edge <= changed, "of what was coded again " + who + " plays the first or the last"
                + " 20 ms as another sound: a share of " + Math.round(edge * 1000) / 1000.0 + " is changed in " + edged);
        var hiss = was.samples.length > 2 ? 0.13 : switch (codec) {
            case AAC -> 0.06;
            case VORBIS -> 0.04;
            case OPUS, MP3 -> 0.03;
            case AC3 -> 0.01;
            default -> 0.001;
        };
        run.expect("same." + who + "-noise", hissing <= hiss, "of what was coded again " + who + " plays a stretch with a share of "
                + Math.round(hissing * 1000) / 1000.0 + " above " + HIGHEST + " Hz that was not there");
        run.expect("same." + who + "-level", level <= louder, "of what was coded again " + who + " plays a stretch by "
                + Math.round(level * 100) / 100.0 + " dB louder or quieter");
    }

    /**
     * How loud each channel comes in when a sound is mixed into fewer: the equations of ITU-R BS.775, which ChannelMixer
     * names, with the channel of the deep tones left out. One channel is the mean of the two.
     */
    private static double[][] mix(int from, int to) {
        var half = Math.sqrt(0.5);
        // left, right, centre, deep tones, left and right behind
        var two = from == 6 ? new double[][]{{1, 0, half, 0, half, 0}, {0, 1, half, 0, 0, half}} : new double[][]{{1, 0}, {0, 1}};
        if (to == 2) {
            return two;
        }
        var one = new double[from];
        for (var channel = 0; channel < from; channel++) {
            one[channel] = (two[0][channel] + two[1][channel]) / 2;
        }
        return new double[][]{one};
    }

    /** The sound mixed into fewer channels. */
    private Heard folded(double[][] mix) {
        var folded = new float[mix.length][samples[0].length];
        for (var out = 0; out < folded.length; out++) {
            for (var channel = 0; channel < samples.length; channel++) {
                for (var index = 0; index < folded[out].length; index++) {
                    folded[out][index] += (float) (mix[out][channel] * samples[channel][index]);
                }
            }
        }
        return new Heard(rate, folded);
    }

    /**
     * States that every channel comes into a mix as loud as it has to: how loud it is, is found by the least difference. A
     * quiet channel that is lost among louder ones changes no level and no stretch by much.
     */
    private void weighed(CaseRun run, String who, Heard is, double[][] mix, Codec codec, double gain) {
        var length = Math.min(samples[0].length, is.samples[0].length);
        var many = samples.length;
        if (length <= 4 * SHORT) {
            return;
        }
        var parts = new float[many][];
        for (var channel = 0; channel < many; channel++) {
            parts[channel] = low(samples[channel], rate, HIGHEST);
        }
        var weights = new double[mix.length][];
        var worst = 0.0;
        // of the channels that have no place in it
        var strange = 0.0;
        for (var out = 0; out < mix.length; out++) {
            var other = low(is.samples[out], rate, HIGHEST);
            var table = new double[many][many + 1];
            for (var row = 0; row < many; row++) {
                for (var column = 0; column <= many; column++) {
                    var with = column == many ? other : parts[column];
                    for (var index = 0; index < length; index++) {
                        table[row][column] += (double) parts[row][index] * with[index];
                    }
                }
                table[row][row] *= 1 + 1e-9;
            }
            weights[out] = solved(table);
            for (var channel = 0; channel < many; channel++) {
                var apart = Math.abs(weights[out][channel] / gain - mix[out][channel]);
                worst = Math.max(worst, apart);
                strange = Math.max(strange, mix[out][channel] == 0 ? apart : 0);
            }
        }
        run.measure("same." + who + "-mix", worst);
        run.measure("same." + who + "-strange", strange);
        var brief = length < LONG;
        var most = switch (codec) {
            case FLAC, ALAC -> 0.01;
            case MP3 -> brief ? 0.35 : 0.17;
            default -> codec.isPcm() ? 0.01 : 0.05;
        };
        run.expect("same." + who + "-mix", worst <= most && strange <= (codec == Codec.MP3 ? brief ? 0.08 : 0.03 : 0.01), who + " plays " + many + " channels as a mix of " + Arrays.stream(weights)
                .map(all -> Arrays.stream(all).mapToObj(value -> String.format(Locale.ROOT, "%.3f", value)).toList()).toList());
    }

    /** Solves as many equations as unknowns, each row with its right side last. */
    private static double[] solved(double[][] table) {
        var many = table.length;
        for (var at = 0; at < many; at++) {
            var pivot = at;
            for (var row = at + 1; row < many; row++) {
                pivot = Math.abs(table[row][at]) > Math.abs(table[pivot][at]) ? row : pivot;
            }
            var swap = table[at];
            table[at] = table[pivot];
            table[pivot] = swap;
            for (var row = 0; row < many; row++) {
                var share = row == at || table[at][at] == 0 ? 0 : table[row][at] / table[at][at];
                for (var column = at; column <= many && share != 0; column++) {
                    table[row][column] -= share * table[at][column];
                }
            }
        }
        var found = new double[many];
        for (var at = 0; at < many; at++) {
            found[at] = table[at][at] == 0 ? 0 : table[at][many] / table[at][at];
        }
        return found;
    }

    /** How many samples later the start of a sound comes in another, by the least difference. */
    private static int place(float[] one, float[] other) {
        var best = 0;
        var least = Double.POSITIVE_INFINITY;
        for (var shift = 0; shift <= 2 * AWAY; shift++) {
            // from none outwards, so that equals are no shift
            var later = shift % 2 == 0 ? shift / 2 : -(shift / 2 + 1);
            var from = Math.max(0, -later);
            var length = Math.min(16 * SHORT, Math.min(one.length - from, other.length - from - later));
            if (length < SHORT) {
                continue;
            }
            var noise = 0.0;
            for (var index = from; index < from + length && noise < least * length; index++) {
                noise += (one[index] - other[index + later]) * (one[index] - other[index + later]);
            }
            if (noise / length < least) {
                least = noise / length;
                best = later;
            }
        }
        return best;
    }

    private static double energy(float[] samples, int from, int length) {
        var energy = 0.0;
        for (var index = from; index < from + length; index++) {
            energy += (double) samples[index] * samples[index];
        }
        return energy / Math.max(1, length);
    }

    /** What a sound has up to a frequency, by a filter that shifts nothing. */
    private static float[] low(float[] samples, int rate, int highest) {
        var half = (int) (rate * 7.5 / highest);
        var weights = new double[2 * half + 1];
        var sum = 0.0;
        for (var index = -half; index <= half; index++) {
            var angle = 2 * Math.PI * highest * index / rate;
            weights[index + half] = (index == 0 ? 1 : Math.sin(angle) / angle) * (0.5 + 0.5 * Math.cos(Math.PI * index / (half + 1)));
            sum += weights[index + half];
        }
        var low = new float[samples.length];
        for (var at = 0; at < samples.length; at++) {
            var value = 0.0;
            for (var index = Math.max(0, half - at); index < Math.min(weights.length, samples.length - at + half); index++) {
                value += samples[at - half + index] * weights[index];
            }
            low[at] = (float) (value / sum);
        }
        return low;
    }

    /** The energy of what a sound has above its low part. */
    private static double above(float[] samples, float[] low, int from, int count) {
        var sum = 0.0;
        for (var index = from; index < from + count; index++) {
            sum += (samples[index] - low[index]) * (samples[index] - low[index]);
        }
        return sum / count;
    }

    /** All channels as one, each as loud as the others. */
    private Heard mixed() {
        var one = new float[samples[0].length];
        for (var channel : samples) {
            for (var index = 0; index < one.length; index++) {
                one[index] += channel[index] / samples.length;
            }
        }
        return new Heard(rate, new float[][]{one});
    }

    /**
     * The mean power of each frequency of the first channel. Windows from its start to its end are taken, since those
     * of two rates are not as long as each other, and a sound may start in another way than it goes on.
     */
    private double[] spectrum() {
        var windows = Math.min(16, samples[0].length / WINDOW);
        var mean = new double[WINDOW / 2];
        for (var window = 0; window < windows; window++) {
            var power = spectrum(windows == 1 ? 0 : (int) ((long) (samples[0].length - WINDOW) * window / (windows
                    - 1)));
            for (var index = 0; index < mean.length; index++) {
                mean[index] += power[index] / windows;
            }
        }
        return mean;
    }

    /** The power of each frequency of a window of the first channel, by the fast Fourier transform. */
    private double[] spectrum(int start) {
        var real = new double[WINDOW];
        var imaginary = new double[WINDOW];
        for (var index = 0; index < WINDOW; index++) {
            var target = Integer.reverse(index) >>> 32 - Integer.numberOfTrailingZeros(WINDOW);
            real[target] = samples[0][start + index] * (0.5 - 0.5 * Math.cos(2 * Math.PI * index / WINDOW));
        }
        for (var half = 1; half < WINDOW; half *= 2) {
            for (var step = 0; step < half; step++) {
                var cosine = Math.cos(Math.PI * step / half);
                var sine = -Math.sin(Math.PI * step / half);
                for (var low = step; low < WINDOW; low += 2 * half) {
                    var high = low + half;
                    var re = real[high] * cosine - imaginary[high] * sine;
                    var im = real[high] * sine + imaginary[high] * cosine;
                    real[high] = real[low] - re;
                    imaginary[high] = imaginary[low] - im;
                    real[low] += re;
                    imaginary[low] += im;
                }
            }
        }
        var power = new double[WINDOW / 2];
        for (var index = 0; index < power.length; index++) {
            power[index] = (real[index] * real[index] + imaginary[index] * imaginary[index]) / WINDOW / WINDOW;
        }
        return power;
    }

    /** The power between two frequencies. */
    private double band(double from, double to) {
        var power = spectrum();
        return Arrays.stream(power, (int) Math.min(power.length, from * WINDOW / rate), (int) Math.min(power.length, to
                * WINDOW / rate)).sum();
    }

    /** The most power a frequency between two has. */
    private double peak(double from, double to) {
        var power = spectrum();
        return Arrays.stream(power, (int) Math.max(1, Math.min(power.length, from * WINDOW / rate)), (int) Math.min(
                power.length, to * WINDOW / rate + 1)).max().orElse(0);
    }

    /** The frequency with the most power. */
    private double loudest() {
        var power = spectrum();
        var best = 1;
        for (var index = 1; index < power.length; index++) {
            best = power[index] > power[best] ? index : best;
        }
        return (double) best * rate / WINDOW;
    }
}

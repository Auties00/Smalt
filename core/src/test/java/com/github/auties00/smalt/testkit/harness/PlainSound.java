package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

/**
 * What was played of a file, in enough detail to tell whether ffmpeg plays the same track from the same place: its
 * length, and every channel for a moment near the start, in the middle and near the end.
 */
public final class PlainSound {
    /** Where the moments begin, in milliseconds; the files last a minute. */
    private static final int[] AT = {500, 20_000, 55_000};

    /** The length of a moment, in samples: several frames of any codec. */
    private static final int LENGTH = 8192;

    /** The priming an application may see or not see: two frames of the longest codec, HE-AAC. */
    private static final int SHIFT = 4096;

    /**
     * How well a moment agrees with ffmpeg's, in decibels. Another track, channel or place gives a few decibels at
     * most, and a wrong gain of a tenth 20. Two decoders of one standard differ by rounding alone, but for the dither
     * that an AC-3 decoder draws for the coefficients that were not coded (ATSC A/52 section 7.3.4).
     */
    private static final double AGREES = 25;

    /** Containers and decoders trim the ends in their own ways, by a few frames of the longest codec. */
    private static final double TRIMMED = 0.2;

    private final int rate;
    private final int channels;
    private final float[][][] moments;
    private long frames;

    /**
     * Starts with nothing played.
     *
     * @param rate the sample rate
     * @param channels the number of channels
     */
    public PlainSound(int rate, int channels) {
        this.rate = rate;
        this.channels = channels;
        this.moments = new float[AT.length][channels][LENGTH];
    }

    /**
     * Takes one sample that was played.
     *
     * @param frame its place, counted from the start
     * @param channel its channel
     * @param sample its value, from -1 to 1
     */
    public void add(long frame, int channel, float sample) {
        frames = Math.max(frames, frame + 1);
        for (var moment = 0; moment < AT.length; moment++) {
            var index = frame - (long) AT[moment] * rate / 1000;
            if (index >= 0 && index < LENGTH) {
                moments[moment][channel][(int) index] = sample;
            }
        }
    }

    /**
     * Plays a file to its end.
     *
     * @param reader the reader, at the start of the file
     * @return what it plays
     */
    public static PlainSound of(AudioReader reader) throws Exception {
        var sound = new PlainSound(reader.sampleRate(), reader.layout().channels());
        var frames = 0L;
        for (var block = reader.read(); block != null; block = reader.read()) {
            for (var channel = 0; channel < block.channels(); channel++) {
                for (var frame = 0; frame < block.frames(); frame++) {
                    sound.add(frames + frame, channel, block.plane(channel)[frame]);
                }
            }
            frames += block.frames();
        }
        return sound;
    }

    /**
     * States that ffmpeg plays the same: the track it chooses by itself, at its rate, from its start to its end.
     *
     * @param run the run
     * @param file the file
     */
    public void judge(CaseRun run, Path file) throws IOException {
        var wav = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-vn", "-sn",
                "-c:a", "pcm_f32le", "-f", "wav", "-")).order(ByteOrder.LITTLE_ENDIAN);
        var position = 12;
        var theirChannels = 0;
        var theirRate = 0;
        while (wav.getInt(position) != 0x61746164) {
            if (wav.getInt(position) == 0x20746D66) {
                theirChannels = wav.getShort(position + 10);
                theirRate = wav.getInt(position + 12);
            }
            position += 8 + wav.getInt(position + 4);
        }
        var start = position + 8;
        var theirFrames = (wav.capacity() - start) / (4L * theirChannels);
        var same = rate == theirRate && channels == theirChannels;
        run.expect("plain.track", same, "Smalt plays " + channels + " channels at " + rate + " Hz, ffmpeg "
                + theirChannels + " at " + theirRate);
        run.expect("plain.length", Math.abs((double) frames / rate - (double) theirFrames / theirRate) < TRIMMED,
                "Smalt plays " + frames + " samples, ffmpeg " + theirFrames);
        run.expect("plain.input", frames > (long) AT[1] * rate / 1000 + LENGTH, "too short to compare");
        for (var moment = 0; same && moment < AT.length; moment++) {
            if ((long) AT[moment] * rate / 1000 + LENGTH > Math.max(frames, theirFrames)) {
                // the rule of the length holds both to the same end
                continue;
            }
            var theirs = new float[channels][LENGTH + 2 * SHIFT];
            for (var channel = 0; channel < channels; channel++) {
                for (var index = 0; index < theirs[channel].length; index++) {
                    var frame = (long) AT[moment] * rate / 1000 - SHIFT + index;
                    theirs[channel][index] = frame >= 0 && frame < theirFrames
                            ? wav.getFloat((int) (start + (frame * channels + channel) * 4)) : 0;
                }
            }
            compare(run, moment, theirs);
        }
    }

    private void compare(CaseRun run, int moment, float[][] theirs) {
        var signal = 0.0;
        for (var channel : moments[moment]) {
            for (var sample : channel) {
                signal += sample * sample;
            }
        }
        var least = Double.POSITIVE_INFINITY;
        var shift = 0;
        for (var offset = 0; offset <= 2 * SHIFT; offset++) {
            var noise = 1e-12;
            for (var channel = 0; channel < channels && noise < least; channel++) {
                for (var index = 0; index < LENGTH; index++) {
                    var difference = moments[moment][channel][index] - theirs[channel][offset + index];
                    noise += difference * difference;
                }
            }
            if (noise < least) {
                least = noise;
                shift = offset - SHIFT;
            }
        }
        var ratio = 10 * Math.log10(signal / least);
        run.measure("plain.decibels." + AT[moment], ratio);
        run.measure("plain.shift." + AT[moment], shift);
        run.expect("plain.samples", ratio >= AGREES, "after " + AT[moment] + " ms Smalt agrees with ffmpeg by " + ratio
                + " dB at best, shifted by " + shift + " samples");
    }
}

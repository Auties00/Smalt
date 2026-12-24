package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

/**
 * What was played of a file, in enough detail to tell whether ffmpeg plays the same track from the same place.
 *
 * @param rate the sample rate
 * @param channels the number of channels
 * @param frames the samples of each channel
 * @param window the sum of the channels for a short stretch from {@link #AT} seconds
 */
public record PlainSound(int rate, int channels, long frames, float[] window) {
    /** Where the stretch that is compared begins, in seconds. */
    public static final int AT = 20;

    /** The length of the stretch, in samples: several frames of any codec. */
    public static final int LENGTH = 8192;

    /** The priming an application may see or not see: two frames of the longest codec, HE-AAC. */
    private static final int SHIFT = 4096;

    /**
     * How well the stretch agrees with ffmpeg's, in decibels. Another track, or the same one from another place, is not
     * correlated and gives 0 dB or less. Two decoders of one standard differ by far less than 10 dB says, but for the
     * noise an AAC encoder leaves to the decoder, which each draws for itself.
     */
    private static final double AGREES = 10;

    /** Containers and decoders trim the ends in their own ways, by a few frames of the longest codec. */
    private static final double TRIMMED = 0.2;

    /**
     * Plays a file to its end.
     *
     * @param reader the reader, at the start of the file
     * @return what it plays
     */
    public static PlainSound of(AudioReader reader) throws Exception {
        var window = new float[LENGTH];
        var start = (long) AT * reader.sampleRate();
        var frames = 0L;
        for (var block = reader.read(); block != null; block = reader.read()) {
            for (var frame = (int) Math.max(0, start - frames); frame < block.frames(); frame++) {
                var index = frames + frame - start;
                if (index >= LENGTH) {
                    break;
                }
                for (var channel = 0; channel < block.channels(); channel++) {
                    window[(int) index] += block.plane(channel)[frame];
                }
            }
            frames += block.frames();
        }
        return new PlainSound(reader.sampleRate(), reader.layout().channels(), frames, window);
    }

    /**
     * States that ffmpeg plays the same: the track it chooses by itself, at its rate, from its start to its end.
     *
     * @param run the run
     * @param file the file
     * @param sound what Smalt played
     */
    public static void judge(CaseRun run, Path file, PlainSound sound) throws IOException {
        var wav = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-vn", "-sn",
                "-c:a", "pcm_f32le", "-f", "wav", "-")).order(ByteOrder.LITTLE_ENDIAN);
        var position = 12;
        var channels = 0;
        var rate = 0;
        while (wav.getInt(position) != 0x61746164) {
            if (wav.getInt(position) == 0x20746D66) {
                channels = wav.getShort(position + 10);
                rate = wav.getInt(position + 12);
            }
            position += 8 + wav.getInt(position + 4);
        }
        var start = position + 8;
        var frames = (wav.capacity() - start) / (4L * channels);
        run.expect("plain.track", sound.rate() == rate && sound.channels() == channels, "Smalt plays "
                + sound.channels() + " channels at " + sound.rate() + " Hz, ffmpeg " + channels + " at " + rate);
        run.expect("plain.length", Math.abs((double) sound.frames() / sound.rate() - (double) frames / rate) < TRIMMED,
                "Smalt plays " + sound.frames() + " samples, ffmpeg " + frames);
        if (sound.rate() != rate || sound.channels() != channels) {
            return;
        }
        var theirs = new float[LENGTH + 2 * SHIFT];
        for (var index = 0; index < theirs.length; index++) {
            for (var channel = 0; channel < channels; channel++) {
                var frame = (long) AT * rate - SHIFT + index;
                theirs[index] += frame < frames ? wav.getFloat((int) (start + (frame * channels + channel) * 4)) : 0;
            }
        }
        var best = Double.NEGATIVE_INFINITY;
        var signal = 0.0;
        for (var sample : sound.window()) {
            signal += sample * sample;
        }
        var shift = 0;
        for (var offset = 0; offset <= 2 * SHIFT; offset++) {
            var noise = 1e-12;
            for (var index = 0; index < LENGTH; index++) {
                var difference = sound.window()[index] - theirs[offset + index];
                noise += difference * difference;
            }
            var ratio = 10 * Math.log10(signal / noise);
            if (ratio > best) {
                best = ratio;
                shift = offset - SHIFT;
            }
        }
        run.measure("plain.decibels", best);
        run.measure("plain.shift", shift);
        run.expect("plain.samples", best >= AGREES, "after " + AT + " s Smalt agrees with ffmpeg by " + best
                + " dB at best, shifted by " + shift + " samples");
    }
}

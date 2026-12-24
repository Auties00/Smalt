package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;

/** What was played of a file, to be held to what ffmpeg plays of it: every channel, from the start to the end. */
public final class PlainSound {
    /** The priming an application may see or not see, in samples: two frames of the longest codec, HE-AAC. */
    private static final int SHIFT = 4096;

    /** The stretch the shift is found by, in samples: several frames of any codec. */
    private static final int STRETCH = 8192;

    /** The samples of a packet of AAC and of USAC. */
    private static final int PACKET = 1024;

    /** Containers and decoders trim the ends in their own ways, by a few frames of the longest codec, in seconds. */
    private static final double TRIMMED = 0.2;

    /**
     * The noise two decoders of one standard may differ by, as a share of the energy of a second: 50 dB below it. Each
     * rounds alone, to 24 bits, or to the 16 bits Java Sound converts to; a gain wrong by one in a hundred is at 40 dB.
     */
    private static final double ROUNDING = 1e-5;

    /**
     * The same for AC-3 and E-AC-3, 25 dB: each decoder draws its own dither for the coefficients that were not coded
     * (ATSC A/52 section 7.3.4).
     */
    private static final double DITHER = 3.2e-3;

    private final int rate;
    private final int channels;
    private float[] samples;
    private int length;

    /**
     * Starts with nothing played.
     *
     * @param rate the sample rate
     * @param channels the number of channels
     */
    public PlainSound(int rate, int channels) {
        this.rate = rate;
        this.channels = channels;
        this.samples = new float[60 * rate * channels];
    }

    /**
     * Takes the next sample that was played, the channels of a frame one after the other.
     *
     * @param sample its value, from -1 to 1
     */
    public void add(float sample) {
        if (length == samples.length) {
            samples = Arrays.copyOf(samples, samples.length * 2);
        }
        samples[length++] = sample;
    }

    /**
     * Plays a file to its end.
     *
     * @param reader the reader, at the start of the file
     * @return what it plays
     */
    public static PlainSound of(AudioReader reader) throws Exception {
        var sound = new PlainSound(reader.sampleRate(), reader.layout().channels());
        for (var block = reader.read(); block != null; block = reader.read()) {
            for (var frame = 0; frame < block.frames(); frame++) {
                for (var channel = 0; channel < block.channels(); channel++) {
                    sound.add(block.plane(channel)[frame]);
                }
            }
        }
        return sound;
    }

    /**
     * States that ffmpeg plays the same: the track it chooses by itself, at its rate, from its start to its end.
     *
     * @param run the run
     * @param file the file
     * @param format the container and the codec, as the rows of {@link Samples} name them
     */
    public void judge(CaseRun run, Path file, String format) throws IOException {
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
        var frames = length / channels;
        var theirFrames = (wav.capacity() - start) / (4 * theirChannels);
        run.expect("plain.track", rate == theirRate && channels == theirChannels, "Smalt plays " + channels
                + " channels at " + rate + " Hz, ffmpeg " + theirChannels + " at " + theirRate);
        if (rate != theirRate || channels != theirChannels) {
            return;
        }
        run.expect("plain.length", Math.abs(frames - theirFrames) < TRIMMED * rate, "Smalt plays " + frames
                + " samples, ffmpeg " + theirFrames);
        var theirs = new float[theirFrames * channels];
        wav.position(start).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(theirs);
        var shift = shift(theirs);
        run.measure("plain.shift", shift);
        // ffmpeg applies the priming of every format here but that of a CAF file, where it plays the first packet too
        run.expect("plain.shift", shift == 0 || format.equals("caf/aac") && shift == PACKET, "ffmpeg plays the sound "
                + shift + " samples later");
        // one shift for all of it: a sample left out or put in anywhere makes everything after it differ
        var limit = format.endsWith("ac3") ? DITHER : ROUNDING;
        var ends = Math.min(frames, theirFrames - shift);
        var first = Math.max(0, -shift);
        if (format.endsWith("/usac")) {
            // the first access unit apart: what it overlaps with is in the AudioPreRoll of the stream
            run.expect("plain.start", noise(theirs, shift, first, PACKET) <= limit, "the first packet differs from"
                    + " ffmpeg's");
            first = PACKET;
        }
        var most = 0.0;
        for (var from = first; from < ends; from += rate) {
            var noise = noise(theirs, shift, from, Math.min(from + rate, ends));
            most = Math.max(most, noise);
            if (noise > limit) {
                run.expect("plain.samples", false, "the second from sample " + from + " differs from ffmpeg's by "
                        + -10 * Math.log10(noise) + " dB, shifted by " + shift + " samples");
                break;
            }
        }
        run.measure("plain.decibels", most == 0 ? 999 : -10 * Math.log10(most));
    }

    /** Returns the energy of the difference as a share of that of the sound, between two samples. */
    private double noise(float[] theirs, int shift, int from, int to) {
        var signal = 1e-9;
        var noise = 0.0;
        for (var index = from * channels; index < to * channels; index++) {
            var difference = samples[index] - theirs[index + shift * channels];
            signal += samples[index] * samples[index];
            noise += difference * difference;
        }
        return noise / signal;
    }

    /** Returns how many samples later ffmpeg plays what Smalt plays, by the best match near the start. */
    private int shift(float[] theirs) {
        var least = Double.POSITIVE_INFINITY;
        var shift = 0;
        // no shift first, so that it wins where the sound repeats
        for (var step = 0; step <= 2 * SHIFT; step++) {
            var offset = step % 2 == 0 ? step / 2 : -(step + 1) / 2;
            var noise = 0.0;
            for (var index = SHIFT * channels; index < (SHIFT + STRETCH) * channels && noise < least; index++) {
                var difference = samples[index] - theirs[index + offset * channels];
                noise += difference * difference;
            }
            if (noise < least) {
                least = noise;
                shift = offset;
            }
        }
        return shift;
    }
}

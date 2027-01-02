package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.Speaker;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * A decoded sound, channel by channel.
 *
 * @param rate the sampling rate
 * @param planes the samples of each channel, full scale at one
 * @param speakers what each channel is, or empty where the source of the samples does not say
 */
record Pcm(int rate, float[][] planes, List<Speaker> speakers) {
    int frames() {
        return planes.length == 0 ? 0 : planes[0].length;
    }

    int channels() {
        return planes.length;
    }

    /** {@return the first samples of this sound, or all where it has no more} */
    Pcm upTo(int frames) {
        return frames >= frames() ? this : new Pcm(rate, java.util.Arrays.stream(planes).map(plane -> java.util.Arrays.copyOf(plane,
                frames)).toArray(float[][]::new), speakers);
    }

    /**
     * {@return this sound of 16 bits with the samples put right that went over the end of their range where another one is louder than full scale}
     * libxaac has no limiter here, so 1.03 comes out as -0.97; every other difference stays.
     */
    Pcm unwrapped(Pcm other) {
        var right = new float[planes.length][];
        for (var channel = 0; channel < planes.length; channel++) {
            right[channel] = planes[channel].clone();
            for (var index = 0; channel < other.planes.length && index < Math.min(right[channel].length, other.planes[channel].length); index++) {
                var loud = other.planes[channel][index];
                if (Math.abs(loud) >= 1 && Math.abs(loud - right[channel][index]) > 1.9) {
                    right[channel][index] += 2 * Math.signum(loud);
                }
            }
        }
        return new Pcm(rate, right, speakers);
    }

    /** Reads what an open reader gives from where it stands to its end. */
    static Pcm of(AudioReader reader) throws Exception {
        var channels = reader.layout().channels();
        var planes = new float[channels][1 << 16];
        var length = 0;
        for (var block = reader.read(); block != null; block = reader.read()) {
            if (block.channels() != channels) {
                throw new IllegalStateException("a block of " + block.channels() + " channels in a sound of " + channels);
            }
            for (var channel = 0; channel < channels; channel++) {
                if (planes[channel].length < length + block.frames()) {
                    planes[channel] = Arrays.copyOf(planes[channel], Math.max(length + block.frames(), 2 * length));
                }
                System.arraycopy(block.plane(channel), 0, planes[channel], length, block.frames());
            }
            length += block.frames();
        }
        for (var channel = 0; channel < channels; channel++) {
            planes[channel] = Arrays.copyOf(planes[channel], length);
        }
        return new Pcm(reader.sampleRate(), planes, reader.layout().speakers());
    }

    /** Reads the integer or float samples of a WAVE file. */
    static Pcm wav(Path file) throws IOException {
        return wav(Files.readAllBytes(file), file.getFileName().toString());
    }

    /** Reads the integer or float samples of a WAVE file, whose sizes a tool that wrote into a pipe may not know. */
    static Pcm wav(byte[] bytes, String name) {
        var data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        var tag = 0;
        var channels = 0;
        var rate = 0;
        var bits = 0;
        var position = 12;
        while (position + 8 <= bytes.length) {
            var size = Integer.toUnsignedLong(data.getInt(position + 4));
            switch (data.getInt(position)) {
                case 0x20746D66 -> {
                    tag = data.getShort(position + 8);
                    channels = data.getShort(position + 10);
                    rate = data.getInt(position + 12);
                    bits = data.getShort(position + 22);
                    tag = tag == (short) 0xFFFE ? data.getShort(position + 32) : tag;
                }
                case 0x61746164 -> {
                    var start = position + 8;
                    var width = bits / 8;
                    var frames = (int) (Math.min(size, bytes.length - start) / (width * channels));
                    var planes = new float[channels][frames];
                    for (int frame = 0, at = start; frame < frames; frame++) {
                        for (var channel = 0; channel < channels; channel++, at += width) {
                            planes[channel][frame] = sample(data, at, bits, tag == 3);
                        }
                    }
                    return new Pcm(rate, planes, List.of());
                }
                default -> {
                }
            }
            position = (int) Math.min(Integer.MAX_VALUE - 16, position + 8 + size + (size & 1));
        }
        throw new IllegalStateException(name + " holds no samples");
    }

    private static float sample(ByteBuffer data, int at, int bits, boolean real) {
        return switch (bits) {
            case 16 -> data.getShort(at) / 32768f;
            case 24 -> ((data.get(at) & 0xFF) | (data.get(at + 1) & 0xFF) << 8 | data.get(at + 2) << 16) / 8388608f;
            case 32 -> real ? data.getFloat(at) : data.getInt(at) / 2147483648f;
            default -> throw new IllegalStateException("samples of " + bits + " bits");
        };
    }
}

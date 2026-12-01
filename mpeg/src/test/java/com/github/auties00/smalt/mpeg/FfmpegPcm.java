package com.github.auties00.smalt.mpeg;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * ffmpeg's decode of the first audio stream of a file, as interleaved 32-bit float samples written to a file and
 * read back in order, for decodes too long to hold on the heap next to the decode they are compared with (a feature
 * film of 5.1 is about 750 MB of float samples). Closing it deletes the file.
 */
public final class FfmpegPcm implements AutoCloseable {
    private final Path file;
    private final DataInputStream input;
    private final long samples;

    private FfmpegPcm(Path file) throws IOException {
        this.file = file;
        this.samples = Files.size(file) / Float.BYTES;
        this.input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16));
    }

    /**
     * Decodes the first audio stream of a file with ffmpeg into {@code output}.
     *
     * @param input          the file to decode
     * @param output         the file the samples are written to, deleted on {@link #close()}
     * @param inputArguments ffmpeg arguments placed before {@code -i}
     * @return the samples, positioned at the first
     */
    public static FfmpegPcm decode(Path input, Path output, List<String> inputArguments) {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y"));
        arguments.addAll(inputArguments);
        arguments.addAll(List.of("-i", input.toString(), "-map", "0:a:0", "-f", "f32le", output.toString()));
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(10), arguments);
        try {
            return new FfmpegPcm(output);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * Returns the number of samples, over all channels.
     *
     * @return the number of samples
     */
    public long samples() {
        return samples;
    }

    /**
     * Reads the next sample.
     *
     * @return the sample
     * @throws UncheckedIOException if every sample was read
     */
    public float next() {
        try {
            return Float.intBitsToFloat(Integer.reverseBytes(input.readInt()));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @Override
    public void close() {
        try {
            input.close();
            Files.deleteIfExists(file);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}

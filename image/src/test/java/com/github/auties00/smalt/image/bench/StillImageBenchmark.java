package com.github.auties00.smalt.image.bench;

import com.github.auties00.smalt.MediaRuntime;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.png.PngDecoder;
import com.github.auties00.smalt.image.png.PngEncoder;
import com.github.auties00.smalt.image.png.PngEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpEncoder;
import com.github.auties00.smalt.image.webp.WebpEncoderOptions;
import com.github.auties00.smalt.io.MediaSource;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Times the still image rows of the README's Performance section that {@code tools/readme/stillimage_bench.py}
 * compares with FFmpeg: one operation codes one whole image of {@code file}, a PNG that the encodes decode once in
 * the setup, on the module's shared pool, whose size is the JVM's {@code smalt.threads}. The script runs one fork per
 * round, interleaved with FFmpeg, and passes the warm-up and the thread count; a fork without the Vector API
 * kernels fails, so that no scalar number reaches the comparison.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class StillImageBenchmark {
    private static final WebpEncoderOptions LOSSY = WebpEncoderOptions.builder().quality(75).method(4).build();
    private static final WebpEncoderOptions LOSSLESS = WebpEncoderOptions.builder().lossless(true).quality(75)
            .method(4).build();

    @Param("")
    public String file;

    private byte[] png;
    private Picture picture;
    private PngEncoderOptions pngOptions;

    @Setup(Level.Trial)
    public void setup() throws IOException, MediaException, InterruptedException {
        if (!MediaRuntime.isVectorized()) {
            throw new IllegalStateException("the Vector API kernels are off: add --add-modules jdk.incubator.vector"
                    + " (and -Dsmalt.simd=true on Windows)");
        }
        png = Files.readAllBytes(Path.of(file));
        picture = PngDecoder.decode(MediaSource.of(png)).picture();
        pngOptions = PngEncoderOptions.builder().compressionLevel(6).build();
    }

    @Benchmark
    public byte[] webpLossy() throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        return WebpEncoder.encode(picture, LOSSY);
    }

    @Benchmark
    public byte[] webpLossless() throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        return WebpEncoder.encode(picture, LOSSLESS);
    }

    @Benchmark
    public byte[] pngEncode() throws MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        return PngEncoder.encode(picture, pngOptions);
    }

    @Benchmark
    public DecodedImage pngDecode() throws MediaException, InterruptedException {
        return PngDecoder.decode(MediaSource.of(png));
    }
}

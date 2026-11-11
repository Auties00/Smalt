package com.github.auties00.smalt.image.behavior;

import com.github.auties00.smalt.testkit.container.ReaderAsserts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Decodes VP8 video through the I/O behavior harness ({@link ReaderAsserts}) over the container samples (core's
 * {@code src/test/resources/samples}), comparing each with its per-frame CRC dump under
 * {@code src/test/resources/dumps}.
 */
@DisplayName("VP8 decoder I/O behaviors")
class Vp8BehaviorTest {
    private static final Path SAMPLES = Path.of("..", "core", "src", "test", "resources", "samples");

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"matroska/vp8-alpha.webm"})
    @DisplayName("samples: identical frames under every source behavior and clean faults")
    void sample(String sample) throws IOException {
        ReaderAsserts.video(sample, Files.readAllBytes(SAMPLES.resolve(sample))).run();
    }
}

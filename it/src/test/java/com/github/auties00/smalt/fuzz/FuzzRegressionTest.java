package com.github.auties00.smalt.fuzz;

import com.github.auties00.smalt.testkit.fuzz.FuzzRegressions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Stream;

@DisplayName("structured fuzz targets: seeds and saved findings")
class FuzzRegressionTest {
    @TestFactory
    @DisplayName("replays every seed and finding, and accepts every valid seed")
    Stream<DynamicNode> replay() throws IOException {
        // one description runs ffmpeg, ffprobe and MP4Box many times: 16 s for the slowest one alone, a minute beside others
        return FuzzRegressions.replay(Set.of(), Duration.ofMinutes(5), StructuredFuzzTest.class);
    }
}

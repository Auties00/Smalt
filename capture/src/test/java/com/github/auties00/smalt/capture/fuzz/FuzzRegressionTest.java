package com.github.auties00.smalt.capture.fuzz;

import com.github.auties00.smalt.testkit.fuzz.FuzzRegressions;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.TestFactory;

import java.util.stream.Stream;

@DisplayName("capture fuzz targets: seeds and saved findings")
class FuzzRegressionTest {
    @TestFactory
    @DisplayName("replays every seed and finding, and accepts every valid seed")
    Stream<DynamicNode> replay() throws IOException {
        return FuzzRegressions.replay(CaptureFuzzTest.class);
    }
}

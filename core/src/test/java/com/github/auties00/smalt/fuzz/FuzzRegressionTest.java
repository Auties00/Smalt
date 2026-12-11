package com.github.auties00.smalt.fuzz;

import com.github.auties00.smalt.testkit.fuzz.FuzzRegressions;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.TestFactory;

import java.util.stream.Stream;

@DisplayName("core fuzz targets: seeds and saved findings")
class FuzzRegressionTest {
    @TestFactory
    @DisplayName("replays every seed and finding, and accepts every valid seed")
    Stream<DynamicNode> replay() throws IOException {
        return FuzzRegressions.replay(DemuxerFuzzTest.class, ProbeFuzzTest.class, TagFuzzTest.class,
                SubtitleFuzzTest.class, ColorFuzzTest.class, PcmFuzzTest.class, RemuxFuzzTest.class,
                GainMapFuzzTest.class, CompressionFuzzTest.class, ElementaryFuzzTest.class,
                FontFuzzTest.class, EncryptionFuzzTest.class, DolbyVisionFuzzTest.class,
                HttpSourceFuzzTest.class, TranscodeFuzzTest.class, StreamingFuzzTest.class);
    }
}

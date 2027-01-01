package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.stream.Stream;

/** The hosted pictures of other makers look as in the decoder of their format, on every way to them. */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Hosted pictures")
class HostedPictureTest {
    @TestFactory
    @DisplayName("pictures of every format")
    Stream<DynamicTest> pictures() throws Exception {
        return Check.of(HostedPictureTest.class).cases("image", PictureSet.cases(), (shot, run) -> PictureSet.judge(run, shot));
    }
}

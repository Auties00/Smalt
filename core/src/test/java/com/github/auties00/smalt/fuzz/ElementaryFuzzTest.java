package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;
import com.github.auties00.smalt.track.Codec;

/**
 * Fuzz target of the raw video decoder, whose input is in the {@link com.github.auties00.smalt.testkit.fuzz.FuzzPackets}
 * format (the configuration a raw video format).
 */
class ElementaryFuzzTest {
    @FuzzTest
    void rawVideo(byte[] data) throws Exception {
        FuzzMedia.video(Codec.RAW_VIDEO, data);
    }
}

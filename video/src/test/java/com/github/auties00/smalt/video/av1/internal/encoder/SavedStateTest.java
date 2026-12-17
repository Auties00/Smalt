package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.testkit.CopiedState;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Saves the adaptive state of the AV1 encoders, changes every field and restores it: none may keep its change.
 */
@DisplayName("saved AV1 encoder state")
class SavedStateTest {
    @Test
    @DisplayName("restores every field of the real-time rate control")
    void realtime() throws Exception {
        CopiedState.assertCopiesEveryField(new RateControl(), new RateControl(), RateControl::copyFrom, Set.of(),
                Map.of("cyclicRefresh", new CyclicRefresh(8, 6)));
    }

    @Test
    @DisplayName("restores every field of the cyclic refresh")
    void cyclicRefresh() throws Exception {
        CopiedState.assertCopiesEveryField(new CyclicRefresh(8, 6), new CyclicRefresh(8, 6), CyclicRefresh::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the frame times")
    void timing() throws Exception {
        var seq = new SequenceHeader();
        CopiedState.assertCopiesEveryField(new FrameTiming(), new FrameTiming(), FrameTiming::copyFrom, Set.of(),
                Map.of("seq", seq, "stream", new DecoderModel(seq), "segment", new DecoderModel(seq)));
    }

    @Test
    @DisplayName("restores every field of the good-quality rate control")
    void good() throws Exception {
        CopiedState.assertCopiesEveryField(new GoodRateControl(), new GoodRateControl(), GoodRateControl::copyFrom,
                Set.of(), Map.of("modifiedErrors", new double[4], "planTypes", new FrameUpdateType[4],
                        "planDepths", new int[4]));
    }

    @Test
    @DisplayName("restores every field of the whole-sample motion decision")
    void integerMv() throws Exception {
        CopiedState.assertCopiesEveryField(new IntegerMvDecision(16, 16), new IntegerMvDecision(16, 16),
                IntegerMvDecision::copyFrom, Set.of(), Map.of("current", new short[256], "previous", new short[256]));
    }

    @Test
    @DisplayName("keeps one copy until the picture size changes")
    void sizes() {
        var refresh = new CyclicRefresh(8, 6);
        var kept = refresh.saveTo(null);
        assertNotSame(refresh, kept);
        assertSame(kept, refresh.saveTo(kept));
        assertNotSame(kept, new CyclicRefresh(6, 8).saveTo(kept));
        var decision = new IntegerMvDecision(16, 16);
        var copy = decision.saveTo(null);
        assertSame(copy, decision.saveTo(copy));
        assertNotSame(copy, new IntegerMvDecision(16, 8).saveTo(copy));
    }
}

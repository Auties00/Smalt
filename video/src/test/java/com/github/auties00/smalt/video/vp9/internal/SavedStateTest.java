package com.github.auties00.smalt.video.vp9.internal;

import com.github.auties00.smalt.testkit.CopiedState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Saves the adaptive state of the VP9 encoders, changes every field and restores it: none may keep its change.
 */
@DisplayName("saved VP9 encoder state")
class SavedStateTest {
    @Test
    @DisplayName("restores every field of the real-time rate control")
    void realtime() throws Exception {
        CopiedState.assertCopiesEveryField(new Vp9RtRateControl(), new Vp9RtRateControl(), Vp9RtRateControl::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the cyclic refresh")
    void cyclicRefresh() throws Exception {
        CopiedState.assertCopiesEveryField(new Vp9RtCyclicRefresh(6, 8), new Vp9RtCyclicRefresh(6, 8),
                Vp9RtCyclicRefresh::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the noise estimate")
    void noise() throws Exception {
        CopiedState.assertCopiesEveryField(new Vp9RtNoiseEstimate(64, 48), new Vp9RtNoiseEstimate(64, 48),
                Vp9RtNoiseEstimate::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the sources of the cost tables")
    void costs() throws Exception {
        CopiedState.assertCopiesEveryField(new Vp9RtEncoder.CostSources(), new Vp9RtEncoder.CostSources(),
                Vp9RtEncoder.CostSources::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the good-quality rate control")
    void good() throws Exception {
        CopiedState.assertCopiesEveryField(new Vp9GoodRateControl(64, 48), new Vp9GoodRateControl(64, 48),
                Vp9GoodRateControl::copyFrom);
    }
}

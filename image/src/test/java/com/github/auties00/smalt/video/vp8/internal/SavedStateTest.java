package com.github.auties00.smalt.video.vp8.internal;

import com.github.auties00.smalt.testkit.CopiedState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Saves the rate control of the VP8 encoders, changes every field and restores it: none may keep its change.
 */
@DisplayName("saved VP8 encoder state")
class SavedStateTest {
    @ParameterizedTest(name = "{0} layers")
    @ValueSource(ints = {1, 3})
    @DisplayName("restores every field of the real-time rate control")
    void realtime(int layers) throws Exception {
        CopiedState.assertCopiesEveryField(new RtRateControl(40, layers), new RtRateControl(40, layers),
                RtRateControl::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the good-quality rate control")
    void good() throws Exception {
        CopiedState.assertCopiesEveryField(new GoodRateControl(40, 40 * 256), new GoodRateControl(40, 40 * 256),
                GoodRateControl::copyFrom);
    }
}

package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.testkit.CopiedState;
import com.github.auties00.smalt.video.h264.encoder.internal.PassRecords;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcRateControl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

/**
 * Saves the adaptive state of the HEVC encoder, changes every field and restores it: none may keep its change.
 */
@DisplayName("saved HEVC encoder state")
class SavedStateTest {
    private static EncoderSettings settings(HevcRateControl rateControl, PassRecords records) throws Exception {
        return EncoderSettings.of(64, 64, HevcEncoderOptions.defaults().toBuilder().rateControl(rateControl)
                .bitrate(500_000).build(), records, null);
    }

    @Test
    @DisplayName("restores every field of the rate control")
    void rateControl() throws Exception {
        var settings = settings(HevcRateControl.AVERAGE_BITRATE, null);
        CopiedState.assertCopiesEveryField(new RateController(settings), new RateController(settings),
                RateController::copyFrom, Set.of("s"), Map.of());
    }

    @Test
    @DisplayName("restores the plan of a second pass")
    void secondPass() throws Exception {
        var records = new PassRecords(new byte[]{PassRecords.INTRA, PassRecords.PREDICTED}, new int[]{26, 28},
                new long[]{40_000, 9_000}, new double[]{0.04, 0.04});
        var settings = settings(HevcRateControl.AVERAGE_BITRATE, records);
        CopiedState.assertCopiesEveryField(new RateController(settings), new RateController(settings),
                RateController::copyFrom, Set.of("s", "records", "anchor", "stepFactor", "logStep", "invariant"),
                Map.of());
    }

    @Test
    @DisplayName("restores every field of the buffer model")
    void buffer() throws Exception {
        var settings = settings(HevcRateControl.CONSTANT_BITRATE, null);
        CopiedState.assertCopiesEveryField(new HrdModel(settings), new HrdModel(settings), HrdModel::copyFrom,
                Set.of("message", "sei", "filler"), Map.of());
    }
}

package com.github.auties00.smalt.video.h264.encoder.internal;

import com.github.auties00.smalt.testkit.CopiedState;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264RateControl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

/**
 * Saves the adaptive state of the H.264 encoder, changes every field and restores it: none may keep its change.
 */
@DisplayName("saved H.264 encoder state")
class SavedStateTest {
    /**
     * The arrays of a two-pass plan that only its constructor writes.
     */
    private static final Set<String> PLAN_CONSTANTS = Set.of("records", "anchor", "stepFactor", "logStep", "invariant");

    private static final PassRecords RECORDS = new PassRecords(new byte[]{PassRecords.INTRA, PassRecords.PREDICTED,
            PassRecords.BIDIRECTIONAL, PassRecords.PREDICTED}, new int[]{26, 28, 30, 28},
            new long[]{40_000, 9_000, 3_000, 8_000}, new double[]{0.04, 0.04, 0.04, 0.04});

    private static RateController controller(PassRecords records) throws Exception {
        var options = H264EncoderOptions.defaults().toBuilder().rateControl(H264RateControl.AVERAGE_BITRATE)
                .bitrate(500_000).build();
        var config = EncoderConfig.of(64, 48, options);
        return new RateController(records == null ? config : config.withPass(records, null));
    }

    @Test
    @DisplayName("restores every field of the rate control")
    void rateControl() throws Exception {
        CopiedState.assertCopiesEveryField(controller(null), controller(null), RateController::copyFrom);
    }

    @Test
    @DisplayName("restores every field of the rate control of a second pass, its plan included")
    void secondPass() throws Exception {
        CopiedState.assertCopiesEveryField(controller(RECORDS), controller(RECORDS), RateController::copyFrom,
                PLAN_CONSTANTS, Map.of());
    }

    @Test
    @DisplayName("restores every field of a two-pass plan")
    void plan() throws Exception {
        CopiedState.assertCopiesEveryField(new TwoPassPlan(RECORDS, 500_000, 2), new TwoPassPlan(RECORDS, 500_000, 2),
                TwoPassPlan::copyFrom, PLAN_CONSTANTS, Map.of());
    }

    @Test
    @DisplayName("restores every field of the buffer model")
    void buffer() throws Exception {
        var settings = new EncoderSettings(EncoderConfig.of(64, 48, H264EncoderOptions.defaults().toBuilder()
                .rateControl(H264RateControl.CONSTANT_BITRATE).bitrate(500_000).hrd(true).build()));
        CopiedState.assertCopiesEveryField(new HrdModel(settings), new HrdModel(settings), HrdModel::copyFrom,
                Set.of("message", "sei", "filler"), Map.of());
    }
}

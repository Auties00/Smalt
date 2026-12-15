package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.video.av1.internal.TaskContext;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Makes the in-loop filters of a real-time inter frame fail with an unchecked exception, as a defect of the encoder
 * would, after the row wavefront started the follower that codes the rows' symbols, and checks that the exception
 * reaches the caller unchanged, that the follower does not run after the call returns, and that the encoder still
 * encodes.
 */
@DisplayName("AV1 frame encoder after failing filters")
class FrameEncoderFailureTest {
    private static final int WIDTH = 352;

    private static final int HEIGHT = 288;

    private static final Duration LIMIT = Duration.ofMinutes(2);

    private static FrameParams params(int index, boolean key) {
        var p = new FrameParams();
        p.key = key;
        p.orderHint = index;
        p.qindex = 100;
        p.refreshFlags = 1;
        p.allowHighPrecisionMv = true;
        p.lfLevelY[0] = 12;
        p.lfLevelY[1] = 12;
        p.lfLevelU = 12;
        p.lfLevelV = 12;
        p.cdefYStrength = 9;
        p.cdefUvStrength = 9;
        return p;
    }

    @Test
    @DisplayName("ends the follower before the exception of the filters propagates")
    void failingFilters() throws Exception {
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, 4);
        var units = new ArrayList<byte[]>();
        var recons = new ArrayList<byte[]>();
        assertTimeoutPreemptively(LIMIT, () -> {
            var encoder = new FrameEncoder(WIDTH, HEIGHT, ColorInfo.BT601_LIMITED, 8, MediaLimits.DEFAULT);
            try {
                encoder.encode(pictures.get(0), params(0, true));
                var sizesField = FrameEncoder.class.getDeclaredField("tileSizes");
                sizesField.setAccessible(true);
                var sizes = (int[]) sizesField.get(encoder);
                Arrays.fill(sizes, -1);
                var filterTasks = FrameEncoder.class.getDeclaredField("filterTasks");
                filterTasks.setAccessible(true);
                // a context missing for every band makes the threaded filters throw
                filterTasks.set(encoder, new TaskContext[ParallelBands.THREADS + 1]);
                var failure = assertThrows(NullPointerException.class,
                        () -> encoder.encode(pictures.get(1), params(1, false)));
                assertTrue(Arrays.stream(failure.getStackTrace())
                        .anyMatch(frame -> frame.getMethodName().contains("filterRows")), "not thrown by the filters");
                var returned = sizes.clone();
                // a follower left running or queued would write the tile sizes now
                Thread.sleep(300);
                assertArrayEquals(returned, sizes, "the follower ran after the call returned");
                filterTasks.set(encoder, new TaskContext[0]);
                for (var i = 2; i < pictures.size(); i++) {
                    units.add(encoder.encode(pictures.get(i), params(i, i == 2)));
                    recons.add(Av1EncTesting.raw(encoder.reference(0), WIDTH, HEIGHT));
                }
            } finally {
                encoder.close();
            }
        });
        var decoded = Av1EncTesting.decode(WIDTH, HEIGHT, units);
        assertEquals(units.size(), decoded.size());
        for (var i = 0; i < decoded.size(); i++) {
            assertArrayEquals(recons.get(i), Av1EncTesting.raw(decoded.get(i)), "frame " + (i + 2));
        }
    }
}

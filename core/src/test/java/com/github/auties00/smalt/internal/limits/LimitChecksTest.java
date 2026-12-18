package com.github.auties00.smalt.internal.limits;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.exception.MediaException.LimitExceeded.Limit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("LimitChecks")
class LimitChecksTest {
    private static final MediaLimits SMALL = MediaLimits.builder().maxDimension(100).maxPixels(5000).maxBytes(1000)
            .build();

    @Nested
    @DisplayName("pictures")
    class Pictures {
        @Test
        @DisplayName("a size read from an input that is not positive is malformed, one a caller passes is a mistake")
        void notPositive() {
            assertThrows(MediaException.Malformed.class, () -> LimitChecks.checkPicture(SMALL, 0, 10));
            assertThrows(MediaException.Malformed.class, () -> LimitChecks.checkPicture(SMALL, 10, -1));
            assertThrows(IllegalArgumentException.class, () -> LimitChecks.checkPictureLimits(SMALL, -1, 10));
            assertThrows(IllegalArgumentException.class, () -> LimitChecks.checkPictureLimits(SMALL, 10, 0));
        }

        @Test
        @DisplayName("names the side or the area that exceeds the limits, with what was asked and allowed")
        void limits() throws Exception {
            LimitChecks.checkPicture(SMALL, 100, 50);
            var wide = assertThrows(MediaException.LimitExceeded.class, () -> LimitChecks.checkPicture(SMALL, 101, 1));
            assertEquals(Limit.DIMENSION, wide.limit());
            assertEquals(101, wide.requested());
            assertEquals(100, wide.allowed());
            var tall = assertThrows(MediaException.LimitExceeded.class,
                    () -> LimitChecks.checkPictureLimits(SMALL, 1, 101));
            assertEquals(Limit.DIMENSION, tall.limit());
            var area = assertThrows(MediaException.LimitExceeded.class,
                    () -> LimitChecks.checkPictureLimits(SMALL, 100, 51));
            assertEquals(Limit.PIXELS, area.limit());
            assertEquals(5100, area.requested());
            assertEquals(5000, area.allowed());
        }
    }

    @Nested
    @DisplayName("arrays and allocations")
    class Arrays {
        @Test
        @DisplayName("an encoder takes a picture whose packed RGBA fits a Java array")
        void encoderSize() {
            assertDoesNotThrow(() -> LimitChecks.checkEncoderSize(16_384, 16_384));
            assertThrows(IllegalArgumentException.class, () -> LimitChecks.checkEncoderSize(65_536, 32_768));
        }

        @Test
        @DisplayName("a capacity past the largest Java array is CapacityExceeded")
        void capacity() throws Exception {
            LimitChecks.checkCapacity(LimitChecks.MAX_ARRAY_BYTES, "file");
            var failure = assertThrows(MediaException.CapacityExceeded.class,
                    () -> LimitChecks.checkCapacity(LimitChecks.MAX_ARRAY_BYTES + 1, "file"));
            assertEquals("the file of " + (LimitChecks.MAX_ARRAY_BYTES + 1) + " bytes exceeds the largest Java array",
                    failure.getMessage());
        }

        @Test
        @DisplayName("an allocation is bounded by the byte limit and by the largest Java array, and never negative")
        void allocation() throws Exception {
            LimitChecks.checkAllocationLimits(SMALL, 1000);
            var failure = assertThrows(MediaException.LimitExceeded.class,
                    () -> LimitChecks.checkAllocationLimits(SMALL, 1001));
            assertEquals(Limit.BYTES, failure.limit());
            assertEquals(1000, failure.allowed());
            var huge = MediaLimits.builder().maxBytes(Long.MAX_VALUE).build();
            var array = assertThrows(MediaException.LimitExceeded.class,
                    () -> LimitChecks.checkAllocationLimits(huge, LimitChecks.MAX_ARRAY_BYTES + 1));
            assertEquals(LimitChecks.MAX_ARRAY_BYTES, array.allowed());
            assertThrows(IllegalArgumentException.class, () -> LimitChecks.checkAllocationLimits(SMALL, -1));
        }

        @Test
        @DisplayName("the pixel budget is four times the area limit, saturated")
        void pixelBudget() {
            assertEquals(20_000, LimitChecks.pixelBudget(SMALL));
            assertEquals(Long.MAX_VALUE, LimitChecks.pixelBudget(MediaLimits.builder().maxPixels(Long.MAX_VALUE / 4 + 1)
                    .build()));
            assertEquals((Long.MAX_VALUE / 4) * 4, LimitChecks.pixelBudget(MediaLimits.builder()
                    .maxPixels(Long.MAX_VALUE / 4).build()));
        }
    }
}

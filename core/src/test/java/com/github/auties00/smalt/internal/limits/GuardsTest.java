package com.github.auties00.smalt.internal.limits;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the explicit input checks and the unlimited probe limits.
 */
class GuardsTest {
    @Nested
    @DisplayName("explicit checks")
    class Checks {
        @Test
        @DisplayName("accept a range within the bytes available and return its offset")
        void rangeWithin() throws MediaException.Malformed {
            assertEquals(0, Guards.checkRange(0, 0, 0, "box"));
            assertEquals(3, Guards.checkRange(3, 5, 8, "box"));
            assertEquals(8, Guards.checkRange(8, 0, 8, "box"));
        }

        @Test
        @DisplayName("reject a negative or overflowing range as malformed input, never as a JDK exception")
        void rangeOutside() {
            assertThrows(MediaException.Malformed.class, () -> Guards.checkRange(-1, 1, 8, "box"));
            assertThrows(MediaException.Malformed.class, () -> Guards.checkRange(0, -1, 8, "box"));
            assertThrows(MediaException.Malformed.class, () -> Guards.checkRange(4, 5, 8, "box"));
            assertThrows(MediaException.Malformed.class, () -> Guards.checkRange(9, 0, 8, "box"));
            assertThrows(MediaException.Malformed.class,
                    () -> Guards.checkRange(Long.MAX_VALUE, Long.MAX_VALUE, 8, "box"));
        }

        @Test
        @DisplayName("check an index against the size of a table")
        void index() throws MediaException.Malformed {
            assertEquals(2, Guards.checkIndex(2, 3, "palette"));
            assertThrows(MediaException.Malformed.class, () -> Guards.checkIndex(3, 3, "palette"));
            assertThrows(MediaException.Malformed.class, () -> Guards.checkIndex(-1, 3, "palette"));
        }
    }

    @Test
    @DisplayName("the unlimited probe limits accept the largest sizes and keep the default entry and depth bounds")
    void unlimited() throws MediaException.Malformed, MediaException.LimitExceeded {
        assertEquals(MediaLimits.builder().maxDimension(Integer.MAX_VALUE).maxPixels(Long.MAX_VALUE)
                .maxFrames(Integer.MAX_VALUE).maxChannels(Integer.MAX_VALUE).maxBytes(Long.MAX_VALUE)
                .build(), LimitChecks.UNLIMITED);
        assertEquals(MediaLimits.DEFAULT.maxEntries(), LimitChecks.UNLIMITED.maxEntries());
        assertEquals(MediaLimits.DEFAULT.maxDepth(), LimitChecks.UNLIMITED.maxDepth());
        LimitChecks.checkPicture(LimitChecks.UNLIMITED, Integer.MAX_VALUE, 1);
        LimitChecks.checkChannels(LimitChecks.UNLIMITED, 255);
        LimitChecks.checkFrames(LimitChecks.UNLIMITED, Integer.MAX_VALUE);
    }
}

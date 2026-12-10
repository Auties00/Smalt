package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;

/**
 * Checks the sizes a device reports against {@link MediaLimits#DEFAULT} before the buffers of a session are
 * allocated.
 *
 * <p>A capture takes no limits from the caller, so a size above them is a size the session does not support, not a
 * limit the caller can raise.
 */
public final class CaptureLimits {
    private static final String FEATURE = "capture size";

    private CaptureLimits() {
        throw new AssertionError();
    }

    /**
     * Checks the size of a session's pictures.
     *
     * @param what the source, as named in the failure
     * @param width the width, in pixels
     * @param height the height, in pixels
     * @throws CaptureException.Unsupported if a side or the area is not positive or exceeds the default limits
     */
    public static void checkPicture(String what, int width, int height) throws CaptureException.Unsupported {
        try {
            LimitChecks.checkPicture(MediaLimits.DEFAULT, width, height);
        } catch (MediaException outside) {
            throw new CaptureException.Unsupported(FEATURE, what + " is " + width + "x" + height
                    + " pixels, which is not a size this library captures");
        }
    }

    /**
     * Checks the size of one buffer.
     *
     * @param what the source, as named in the failure
     * @param bytes the size of the buffer, in bytes
     * @throws CaptureException.Unsupported if the buffer exceeds the default limits
     */
    public static void checkAllocation(String what, long bytes) throws CaptureException.Unsupported {
        try {
            LimitChecks.checkAllocation(MediaLimits.DEFAULT, bytes);
        } catch (MediaException outside) {
            throw new CaptureException.Unsupported(FEATURE, what + " needs a buffer of " + bytes
                    + " bytes, more than this library allocates");
        }
    }
}

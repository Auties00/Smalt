package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Builds the error of a video encoder whose input picture does not convert within one array.
 *
 * <p>An encoder converts the pictures it is given to the representation it codes. Their size is fixed when the
 * encoder is constructed, which checks that their conversions fit one Java array, so a conversion never exceeds a
 * capacity. Their representation is the caller's choice: a picture that has no coded form, such as ink separations or
 * a Y'CbCr picture whose matrix has no fixed-point coefficients, is the {@link MediaException.Unsupported} of the
 * encoding call.
 *
 * <p>This class is internal to Smalt and is not part of the public API.
 */
public final class EncoderInput {
    /**
     * Prevents instantiation.
     */
    private EncoderInput() {
        throw new AssertionError();
    }

    /**
     * Returns the error of a conversion that exceeded the capacity the encoder's constructor checked.
     *
     * @param cause the conversion's failure
     * @return the error to throw
     */
    public static AssertionError oversized(MediaException.CapacityExceeded cause) {
        return new AssertionError("the encoder's constructor checked that its pictures convert within one array",
                cause);
    }
}

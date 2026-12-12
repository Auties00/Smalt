package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Builds the exceptions of a video encoder whose input picture cannot be converted to its coded form.
 *
 * <p>An encoder converts the pictures it is given to the representation it codes. Their size is fixed when the
 * encoder is constructed, which checks that their conversions fit one Java array, so a conversion never exceeds a
 * capacity; their representation is the caller's choice, so a picture that has no coded form, such as ink
 * separations or a Y'CbCr picture whose matrix has no fixed-point coefficients, is an illegal argument of the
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
     * Returns the exception of a picture an encoder cannot convert to its coded form.
     *
     * @param cause the conversion's failure
     * @return the exception to throw
     */
    public static IllegalArgumentException unconvertible(MediaException.Unsupported cause) {
        return new IllegalArgumentException("the picture cannot be converted to the encoder's input", cause);
    }

    /**
     * Returns the exception of a frame whose coded form exceeds a size the codec's bitstream can signal, such as
     * the 512 KiB first partition of a VP8 frame; it depends on the picture's content, so no constructor can
     * reject it in advance.
     *
     * @param cause the bitstream writer's failure
     * @return the exception to throw
     */
    public static IllegalArgumentException uncodable(MediaException.CapacityExceeded cause) {
        return new IllegalArgumentException("the picture's coded frame exceeds what the codec's bitstream carries",
                cause);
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

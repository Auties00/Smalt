package com.github.auties00.smalt.audio.mp3;

/**
 * Names the de-emphasis an MPEG audio frame header asks the decoder to apply ({@code emphasis}, ISO/IEC 11172-3
 * 2.4.2.3), which an {@link Mp3Encoder} writes as {@link Mp3EncoderOptions#emphasis()} says.
 *
 * <p>The field declares that the coded audio was pre-emphasized before encoding; a decoder that honors it (Smalt's
 * with {@link Mp3DecoderOptions#deemphasis()}) restores the original response with the matching de-emphasis
 * filter.
 */
public enum Mp3Emphasis {
    /**
     * No emphasis (header value {@code 00}).
     */
    NONE(0),

    /**
     * The 50/15 microsecond characteristic (header value {@code 01}).
     */
    FIFTY_FIFTEEN_MICROSECONDS(1),

    /**
     * The characteristic of ITU-T Recommendation J.17 (header value {@code 11}).
     */
    CCITT_J17(3);

    /**
     * The two-bit header value.
     */
    private final int code;

    Mp3Emphasis(int code) {
        this.code = code;
    }

    /**
     * {@return the two-bit value of the header's {@code emphasis} field}
     */
    public int code() {
        return code;
    }
}

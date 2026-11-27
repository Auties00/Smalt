package com.github.auties00.smalt.image.heic;

/**
 * Enumerates the video codings a {@link HeicEncoder} codes the images of a HEIF file with.
 */
public enum HeicCodec {
    /**
     * HEVC (ITU-T H.265): {@code hvc1} image items with an {@code hvcC} property and {@code hvc1} sequence tracks,
     * announced by the {@code heic} brand, or {@code heix} for the format range extensions profiles, and
     * {@code hevc} ({@code hevx}) for sequences. The HEIC format proper.
     */
    HEVC,

    /**
     * AVC (ITU-T H.264, ISO/IEC 23008-12 Annex E): {@code avc1} image items with an {@code avcC} property and
     * {@code avc1} sequence tracks, announced by the {@code avci} brand and {@code avcs} for sequences. Readable by
     * HEIF readers without an HEVC decoder.
     */
    AVC
}

package com.github.auties00.smalt.image.avif;

/**
 * Names how an {@link AvifEncoder} codes a 16-bit picture, which AV1 cannot code directly: as two image items of
 * at most 12 bits, which a sample transform derived image item ({@code sato}, AVIF 1.2) recombines into 16 bits.
 *
 * <p>The first item holds the most significant bits and is the primary item, so readers without sample transform
 * support show it; the second is hidden. The {@code sato} item references both and is preferred to the first by an
 * alternatives group ({@code altr}). Alpha is split the same way, each half an auxiliary image of its color item.
 *
 * @implNote This implementation takes the three recipes and their expressions from libavif's
 * {@code avifSampleTransformRecipe} ({@code src/sampletransform.c}, BSD 2-Clause).
 */
public enum AvifBitDepthExtension {
    /**
     * The 8 most significant bits in an 8-bit item coded losslessly, and the 8 least significant bits in an 8-bit
     * item at the options' quality: {@code 256 * first | second}.
     */
    SPLIT_8_8,

    /**
     * The 12 most significant bits in a 12-bit item coded losslessly, and the 4 least significant bits scaled to an
     * 8-bit item at the options' quality: {@code 16 * first + second / 16}. A lossy second item is offset by 7
     * before coding, so the truncating division rounds.
     */
    SPLIT_12_4,

    /**
     * The 12 most significant bits in a 12-bit item at the options' quality, and in an 8-bit item at the same
     * quality the difference between the picture and the decoded first item scaled up, offset by 128:
     * {@code 16 * first + second - 128}. The second item overlaps the first by 4 bits and so corrects part of its
     * coding loss; the best choice for lossy coding.
     */
    OVERLAP_12_8
}

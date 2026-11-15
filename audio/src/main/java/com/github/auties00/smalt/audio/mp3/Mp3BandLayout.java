package com.github.auties00.smalt.audio.mp3;

/**
 * Describes the coding bands of one block kind (long, short or mixed) at one sampling rate.
 *
 * <p>A coding band is a scalefactor band of a long block, or a scalefactor band of one window of
 * a short block. Long blocks have 22 coding bands (bands 0 to 20 with a scalefactor, and band 21
 * without); short blocks have 39, ordered band by band and window by window within a band (bands
 * 0 to 11 with scalefactors, band 12 without). Mixed blocks have the long bands that cover the two
 * lowest subbands (8 for MPEG-1, 6 otherwise) followed by the short bands 3 to 12 of every window.
 * Band bounds index the transform output: frequency order for long blocks, window-major
 * ({@code 192 w + f}) for short ones, and for mixed blocks the 36 long lines followed by the short
 * lines of subbands 2 to 31 window-major ({@code 36 + 180 w + f - 12}).
 */
final class Mp3BandLayout {
    /**
     * The first line of the short part of a mixed block, the end of its two long subbands.
     */
    static final int MIXED_LONG_LINES = 36;

    /**
     * Whether this layout codes block type 2: short or mixed blocks.
     */
    final boolean shortBlocks;

    /**
     * Whether this is the mixed-block layout.
     */
    final boolean mixed;

    /**
     * The number of coding bands.
     */
    final int count;

    /**
     * The first transform line of each coding band.
     */
    final int[] start;

    /**
     * The end transform line of each coding band.
     */
    final int[] end;

    /**
     * The short window of each coding band: {@code 0} for every band of a long layout, {@code -1}
     * for the long bands of a mixed layout.
     */
    final int[] window;

    /**
     * The scalefactor index of each coding band in {@link Mp3CodedGranule#scalefactors}, or
     * {@code -1} for the bands without a scalefactor.
     */
    final int[] scalefactor;

    /**
     * The scalefactor band of each coding band, from 0 to 21 for long bands and 0 to 12 for short
     * ones.
     */
    final int[] band;

    /**
     * The center frequency of each coding band in hertz.
     */
    final float[] center;

    /**
     * The transform line of each position of the coding order.
     */
    final int[] order;

    /**
     * The band widths as the decoder walks the spectrum, zero-terminated: the long widths, each
     * short width once per window, or the long widths of a mixed block followed by its short ones.
     */
    final int[] widths;

    /**
     * Creates the long or short layout at a sampling rate.
     *
     * @param rateIndex   the index in {@link Mp3EncoderTables#SAMPLE_RATES}
     * @param shortBlocks whether to describe short blocks
     */
    Mp3BandLayout(int rateIndex, boolean shortBlocks) {
        this(rateIndex, shortBlocks ? Mp3EncoderTables.SHORT_KIND : Mp3EncoderTables.LONG_KIND);
    }

    /**
     * Creates the layout of a block kind at a sampling rate.
     *
     * @param rateIndex the index in {@link Mp3EncoderTables#SAMPLE_RATES}
     * @param kind      {@link Mp3EncoderTables#LONG_KIND}, {@link Mp3EncoderTables#SHORT_KIND} or
     *                  {@link Mp3EncoderTables#MIXED_KIND}; the mixed layout needs a rate whose long
     *                  bands end at line 36 (every rate but 8 kHz)
     */
    Mp3BandLayout(int rateIndex, int kind) {
        this.shortBlocks = kind != Mp3EncoderTables.LONG_KIND;
        this.mixed = kind == Mp3EncoderTables.MIXED_KIND;
        var rate = Mp3EncoderTables.SAMPLE_RATES[rateIndex];
        this.order = new int[576];
        var longBounds = Mp3EncoderTables.longBands(rateIndex);
        var shortBounds = Mp3EncoderTables.shortBands(rateIndex);
        var longCount = 0;
        if (mixed) {
            while (longBounds[longCount] < MIXED_LONG_LINES) {
                longCount++;
            }
            if (longBounds[longCount] != MIXED_LONG_LINES || shortBounds[3] * 3 != MIXED_LONG_LINES) {
                throw new IllegalArgumentException("no mixed-block switch point at " + rate + " Hz");
            }
        } else if (!shortBlocks) {
            longCount = 22;
        }
        var firstShort = mixed ? 3 : 0;
        this.count = longCount + (shortBlocks ? 3 * (13 - firstShort) : 0);
        this.start = new int[count];
        this.end = new int[count];
        this.window = new int[count];
        this.scalefactor = new int[count];
        this.band = new int[count];
        this.center = new float[count];
        this.widths = new int[count + 1];
        var position = 0;
        for (var b = 0; b < longCount; b++) {
            start[b] = longBounds[b];
            end[b] = longBounds[b + 1];
            window[b] = mixed ? -1 : 0;
            scalefactor[b] = b < 21 ? b : -1;
            band[b] = b;
            center[b] = (start[b] + end[b]) * 0.5f * rate / 1152;
            widths[b] = end[b] - start[b];
            for (var i = start[b]; i < end[b]; i++) {
                order[position++] = i;
            }
        }
        if (!shortBlocks) {
            return;
        }
        for (var b = firstShort; b < 13; b++) {
            for (var w = 0; w < 3; w++) {
                var index = longCount + 3 * (b - firstShort) + w;
                var base = mixed ? MIXED_LONG_LINES + 180 * w - 12 : 192 * w;
                start[index] = base + shortBounds[b];
                end[index] = base + shortBounds[b + 1];
                window[index] = w;
                scalefactor[index] = b < 12 ? index : -1;
                band[index] = b;
                center[index] = (shortBounds[b] + shortBounds[b + 1]) * 0.5f * rate / 384;
                widths[index] = shortBounds[b + 1] - shortBounds[b];
                for (var f = shortBounds[b]; f < shortBounds[b + 1]; f++) {
                    order[position++] = base + f;
                }
            }
        }
    }

    /**
     * Returns whether a coding band is a short window band, whose quantizer step the subblock gain
     * of its window lowers.
     *
     * @param codingBand the coding band
     * @return {@code true} for the bands of short windows
     */
    boolean isShort(int codingBand) {
        return shortBlocks && window[codingBand] >= 0;
    }
}

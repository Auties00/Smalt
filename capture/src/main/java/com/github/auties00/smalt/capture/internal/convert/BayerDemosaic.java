package com.github.auties00.smalt.capture.internal.convert;

import com.github.auties00.smalt.image.YuvPicture;

import java.util.Objects;

/**
 * Demosaics raw Bayer sensor frames to 8-bit R'G'B' and converts them to planar 4:2:0.
 *
 * <p>Samples are 8-bit, or 16-bit words in either byte order whose low {@code bits} bits carry the value,
 * laid out as the Linux V4L2 {@code V4L2_PIX_FMT_S{BGGR,GBRG,GRBG,RGGB}{8,10,12,16}} formats describe. Each
 * 2x2 block holds one red, two green and one blue sample in the arrangement {@link Pattern} names
 * (B. E. Bayer, US patent 3,971,065).
 *
 * <p>The interpolation is the textbook bilinear colour filter array interpolation (R. Ramanath, W. Snyder,
 * G. Bilbro and W. Sander, "Demosaicking methods for Bayer color arrays", J. Electronic Imaging 11(3), 2002):
 * <ul>
 *     <li>at a red or blue site, green is the mean of the 4 orthogonal neighbours and the opposite colour
 *     the mean of the 4 diagonal neighbours;</li>
 *     <li>at a green site, the colour of the horizontal neighbours is the mean of the samples on the left
 *     and on the right, and the colour of the vertical neighbours the mean of the samples above and
 *     below.</li>
 * </ul>
 * Pixels of the outer 2x2 blocks (the first and last two rows and columns), which lack some neighbours,
 * are filled from their own block alone: red and blue are the block's red and blue samples, and green is
 * the pixel's own sample at a green site, or the mean of the block's two greens elsewhere.
 *
 * <p>Means are taken of the samples at their full depth and truncated, and the result is then reduced to
 * 8 bits by dropping its {@code bits - 8} low bits; together this is one floor division of the sum. The
 * specifications leave the border handling, the rounding and the order of averaging and depth reduction
 * open: these three choices were measured by black-box comparison with the {@code bayer_*} to
 * {@code rgb24} conversion of the {@code ffmpeg} 8.0 command-line tool (one filter thread), whose output
 * they reproduce byte for byte on random frames.
 */
public final class BayerDemosaic {
    /**
     * The byte position of blue in a {@code B G R X} pixel.
     */
    private static final int BLUE = 0;

    /**
     * The byte position of green in a {@code B G R X} pixel.
     */
    private static final int GREEN = 1;

    /**
     * The byte position of red in a {@code B G R X} pixel.
     */
    private static final int RED = 2;

    /**
     * The color filter arrangement of a 2x2 block, named by its samples in reading order.
     */
    public enum Pattern {
        /**
         * Blue and green on even rows, green and red on odd rows.
         */
        BGGR,

        /**
         * Green and blue on even rows, red and green on odd rows.
         */
        GBRG,

        /**
         * Green and red on even rows, blue and green on odd rows.
         */
        GRBG,

        /**
         * Red and green on even rows, green and blue on odd rows.
         */
        RGGB
    }

    /**
     * The color filter arrangement.
     */
    private final Pattern pattern;

    /**
     * The bytes per sample, 1 or 2.
     */
    private final int bytesPerSample;

    /**
     * Whether a 16-bit sample is stored most significant byte first.
     */
    private final boolean bigEndian;

    /**
     * The significant bits of a sample.
     */
    private final int bits;

    /**
     * The {@code B G R X} byte position of the colour at each site of a 2x2 block, in reading order.
     */
    private final int[] sites;

    /**
     * The scratch samples of the frame being demosaiced, one per site.
     */
    private int[] plane = new int[0];

    /**
     * The scratch {@code B G R X} pixels of {@link #convert}.
     */
    private byte[] scratch = new byte[0];

    /**
     * Creates a demosaicer.
     *
     * @param pattern the color filter arrangement
     * @param bits the significant bits of a sample: 8 for 8-bit samples, 9 to 16 for samples stored in
     * 16-bit words
     * @param bigEndian whether a 16-bit word is stored most significant byte first
     * @throws IllegalArgumentException if {@code bits} lies outside 8 to 16
     */
    public BayerDemosaic(Pattern pattern, int bits, boolean bigEndian) {
        this.pattern = Objects.requireNonNull(pattern, "pattern");
        if (bits < 8 || bits > 16) {
            throw new IllegalArgumentException("invalid sample depth " + bits);
        }
        this.bytesPerSample = bits == 8 ? 1 : 2;
        this.bigEndian = bigEndian;
        this.bits = bits;
        this.sites = new int[4];
        var name = pattern.name();
        for (var site = 0; site < 4; site++) {
            sites[site] = switch (name.charAt(site)) {
                case 'R' -> RED;
                case 'G' -> GREEN;
                default -> BLUE;
            };
        }
    }

    /**
     * Returns the bytes per sample.
     *
     * @return 1 or 2
     */
    public int bytesPerSample() {
        return bytesPerSample;
    }

    /**
     * Demosaics a frame into {@code B G R X} pixels.
     *
     * @param frame the raw Bayer samples
     * @param rows the index in {@code frame} of the first sample of each row, at least {@code height} rows
     * @param width the number of pixels per row, even and at least 2
     * @param height the number of rows, even and at least 2
     * @param out the pixels, {@code 4 * width} bytes per row, {@code height} rows
     * @throws IndexOutOfBoundsException if a row lies outside {@code frame}
     * @throws IllegalArgumentException if {@code width} or {@code height} is odd or less than 2
     */
    public void toBgrx(byte[] frame, int[] rows, int width, int height, byte[] out) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(rows, "rows");
        Objects.requireNonNull(out, "out");
        if (width < 2 || height < 2 || (width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("invalid size " + width + "x" + height);
        }
        Objects.checkFromIndexSize(0, height, rows.length);
        Objects.checkFromIndexSize(0, 4 * width * height, out.length);
        var values = unpack(frame, rows, width, height);
        var reduce = bits - 8;
        for (var y = 0; y < height; y++) {
            var rowBorder = y < 2 || y >= height - 2;
            var at = y * width;
            var o = 4 * at;
            for (var x = 0; x < width; x++, at++, o += 4) {
                var site = ((y & 1) << 1) | (x & 1);
                var own = sites[site];
                if (rowBorder || x < 2 || x >= width - 2) {
                    border(values, width, x, y, reduce, out, o);
                } else if (own == GREEN) {
                    out[o + GREEN] = (byte) (values[at] >>> reduce);
                    out[o + sites[site ^ 1]] = (byte) ((values[at - 1] + values[at + 1]) >>> (reduce + 1));
                    out[o + sites[site ^ 2]] = (byte) ((values[at - width] + values[at + width]) >>> (reduce + 1));
                } else {
                    var orthogonal = values[at - 1] + values[at + 1] + values[at - width] + values[at + width];
                    var diagonal = values[at - width - 1] + values[at - width + 1]
                            + values[at + width - 1] + values[at + width + 1];
                    out[o + own] = (byte) (values[at] >>> reduce);
                    out[o + GREEN] = (byte) (orthogonal >>> (reduce + 2));
                    out[o + (RED + BLUE - own)] = (byte) (diagonal >>> (reduce + 2));
                }
                out[o + 3] = 0;
            }
        }
    }

    /**
     * Demosaics a frame and converts it to the 4:2:0 picture of its size.
     *
     * <p>The frame is demosaiced at the size of {@code out} into a scratch buffer of {@code B G R X}
     * pixels, which is then converted two rows at a time with {@link ConversionKernel#rgbToLuma} and
     * {@link ConversionKernel#rgbToChroma}, as the other R'G'B' capture formats are. The scratch buffer is
     * kept between calls, so an instance must not be shared between threads.
     *
     * @param frame the raw Bayer samples
     * @param rows the index in {@code frame} of the first sample of each row
     * @param coefficients the R'G'B' to Y'CbCr conversion
     * @param kernel the row kernel
     * @param out the picture, whose even size is the size converted
     * @throws IndexOutOfBoundsException if a row lies outside {@code frame}
     */
    public void convert(byte[] frame, int[] rows, YuvCoefficients coefficients, ConversionKernel kernel, YuvPicture out) {
        Objects.requireNonNull(coefficients, "coefficients");
        Objects.requireNonNull(kernel, "kernel");
        var width = out.width();
        var height = out.height();
        var size = 4 * width * height;
        if (scratch.length < size) {
            scratch = new byte[size];
        }
        toBgrx(frame, rows, width, height, scratch);
        var rowBytes = 4 * width;
        var pairs = width / 2;
        for (var row = 0; row < height; row += 2) {
            var upper = row * rowBytes;
            var lower = upper + rowBytes;
            kernel.rgbToLuma(scratch, upper, width, RgbLayout.BGRX, coefficients, out.y(), row * out.yStride());
            kernel.rgbToLuma(scratch, lower, width, RgbLayout.BGRX, coefficients, out.y(), (row + 1) * out.yStride());
            kernel.rgbToChroma(scratch, upper, lower, pairs, RgbLayout.BGRX, coefficients, out.u(), out.v(),
                    (row / 2) * out.uvStride());
        }
    }

    /**
     * Fills a pixel of an outer 2x2 block from the samples of that block alone.
     *
     * @param values the samples
     * @param width the samples per row
     * @param x the pixel's column
     * @param y the pixel's row
     * @param reduce the low bits dropped to reach 8 bits
     * @param out the pixels
     * @param o the index of the pixel's first byte
     */
    private void border(int[] values, int width, int x, int y, int reduce, byte[] out, int o) {
        var block = (y & ~1) * width + (x & ~1);
        var greens = 0;
        for (var site = 0; site < 4; site++) {
            var value = values[block + (site >> 1) * width + (site & 1)];
            if (sites[site] == GREEN) {
                greens += value;
            } else {
                out[o + sites[site]] = (byte) (value >>> reduce);
            }
        }
        var own = ((y & 1) << 1) | (x & 1);
        out[o + GREEN] = sites[own] == GREEN
                ? (byte) (values[y * width + x] >>> reduce)
                : (byte) (greens >>> (reduce + 1));
    }

    /**
     * Reads the samples of a frame into {@link #plane}, one value of {@code bits} bits per site.
     *
     * @param frame the raw Bayer samples
     * @param rows the index in {@code frame} of the first sample of each row
     * @param width the samples per row
     * @param height the number of rows
     * @return the samples, row after row
     * @throws IndexOutOfBoundsException if a row lies outside {@code frame}
     */
    private int[] unpack(byte[] frame, int[] rows, int width, int height) {
        var count = width * height;
        if (plane.length < count) {
            plane = new int[count];
        }
        var values = plane;
        var rowBytes = width * bytesPerSample;
        var mask = (1 << bits) - 1;
        var high = bigEndian ? 0 : 1;
        var low = 1 - high;
        for (var y = 0; y < height; y++) {
            var start = rows[y];
            Objects.checkFromIndexSize(start, rowBytes, frame.length);
            var at = y * width;
            if (bytesPerSample == 1) {
                for (var x = 0; x < width; x++) {
                    values[at + x] = frame[start + x] & 0xFF;
                }
            } else {
                for (var x = 0; x < width; x++) {
                    var index = start + 2 * x;
                    values[at + x] = (((frame[index + high] & 0xFF) << 8) | (frame[index + low] & 0xFF)) & mask;
                }
            }
        }
        return values;
    }
}

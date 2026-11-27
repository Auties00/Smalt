package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.color.YcgcoR;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderSpeed;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Holds the settings of a {@link HeicEncoder}. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class HeicEncoderOptions {
    /**
     * The default quality.
     */
    private static final int DEFAULT_QUALITY = 50;

    /**
     * The largest side of the images of a grid: the largest even side whose square fits the picture size of
     * HEVC level 6.2 (35651584 luma samples), the highest level.
     */
    private static final int MAX_GRID_TILE = 5970;

    /**
     * The options of {@link #defaults()}.
     */
    private static final HeicEncoderOptions DEFAULTS = new Builder().build();

    private final int quality;

    private final int alphaQuality;

    private final HevcEncoderSpeed speed;

    private final OptionalInt bitDepth;

    private final ColorInfo color;

    /**
     * The ICC profile, or {@code null}.
     */
    private final ColorProfile colorProfile;

    private final Orientation orientation;

    /**
     * The Exif metadata, or {@code null}.
     */
    private final byte[] exif;

    /**
     * The XMP metadata, or {@code null}.
     */
    private final byte[] xmp;

    private final boolean premultipliedAlpha;

    private final OptionalInt gridTileSize;

    private final int threads;

    private final MediaLimits limits;

    private final int loopCount;

    private final boolean interFrames;

    private final boolean lossless;

    private final HeicCodec codec;

    /**
     * The chroma format, or {@code null} for automatic.
     */
    private final ChromaFormat chromaFormat;

    /**
     * The largest side of each thumbnail, in the order given.
     */
    private final int[] thumbnailSizes;

    private HeicEncoderOptions(Builder builder) {
        this.quality = builder.quality;
        this.alphaQuality = builder.alphaQuality;
        this.speed = builder.speed;
        this.bitDepth = builder.bitDepth;
        this.color = builder.color;
        this.colorProfile = builder.colorProfile;
        this.orientation = builder.orientation;
        this.exif = builder.exif;
        this.xmp = builder.xmp;
        this.premultipliedAlpha = builder.premultipliedAlpha;
        this.gridTileSize = builder.gridTileSize;
        this.threads = builder.threads;
        this.limits = builder.limits;
        this.loopCount = builder.loopCount;
        this.interFrames = builder.interFrames;
        this.lossless = builder.lossless;
        this.codec = builder.codec;
        this.chromaFormat = builder.chromaFormat;
        this.thumbnailSizes = builder.thumbnailSizes.clone();
    }

    /**
     * Returns the general-purpose settings: HEVC coding, quality 50, alpha at quality 100,
     * {@link HevcEncoderSpeed#BALANCED}, the picture's depth (8 or 10 bits), automatic chroma (4:2:0 for lossy
     * images), full-range BT.601 conversion of RGB pictures with BT.709 primaries and the sRGB transfer
     * ({@link ColorInfo#JPEG}), no metadata, no thumbnail, an image grid only for very large pictures, and
     * animations that loop forever with predicted frames.
     *
     * @return the options
     */
    public static HeicEncoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the {@link #defaults()} with another quality.
     *
     * @param quality the quality, from 0 to 100; see {@link #quality()}
     * @return the options
     * @throws IllegalArgumentException if {@code quality} is not in [0, 100]
     */
    public static HeicEncoderOptions ofQuality(int quality) {
        return new Builder().quality(quality).build();
    }

    /**
     * Returns the settings for archiving: quality 90 at 10 bits per sample with {@link HevcEncoderSpeed#SLOW},
     * so gradients keep their precision.
     *
     * @return the options
     */
    public static HeicEncoderOptions forArchive() {
        return new Builder().quality(90).bitDepth(10).speed(HevcEncoderSpeed.SLOW).build();
    }

    /**
     * Returns the {@link #defaults()} with {@linkplain #lossless() lossless} coding.
     *
     * @return the options
     */
    public static HeicEncoderOptions forLossless() {
        return new Builder().lossless(true).build();
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these options.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the quality, from 0 (smallest) to 100 (best); 50 by default}
     *
     * <p>The quality maps to the HEVC quantizer {@code (100 - quality) * 51 / 100}, rounded to nearest, every
     * image coded at that constant quantizer. Quality 100 is the finest quantization, not lossless; see
     * {@link #lossless()}. Lossless coding ignores the quality.
     */
    public int quality() {
        return quality;
    }

    /**
     * {@return the quality of the alpha plane of a transparent picture, on the scale of {@link #quality()};
     * 100 by default}
     */
    public int alphaQuality() {
        return alphaQuality;
    }

    /**
     * {@return the trade between compression and encoding time; {@link HevcEncoderSpeed#BALANCED} by default}
     */
    public HevcEncoderSpeed speed() {
        return speed;
    }

    /**
     * {@return the bit depth of the coded images, 8, 10 or 12, or empty for automatic; empty by default}
     *
     * <p>Automatic is 8 for 8-bit pictures and 10 for deeper ones. HEVC images are coded in the profile of their
     * depth and {@linkplain #chromaFormat() chroma format}:
     * <table class="striped">
     * <caption>HEVC profiles of still images (of sequences where they differ)</caption>
     * <thead>
     * <tr><th scope="col">Chroma</th><th scope="col">8 bits</th><th scope="col">10 bits</th>
     * <th scope="col">12 bits</th></tr>
     * </thead>
     * <tbody>
     * <tr><td>4:0:0</td><td>Monochrome</td><td>Monochrome 10</td><td>Monochrome 12</td></tr>
     * <tr><td>4:2:0</td><td>Main Still Picture (Main)</td><td>Main 10 Still Picture (Main 10)</td>
     * <td>Main 12</td></tr>
     * <tr><td>4:2:2</td><td>Main 4:4:4 Still Picture (Main 4:4:4)</td><td>Main 4:4:4 10</td>
     * <td>Main 4:2:2 12</td></tr>
     * <tr><td>4:4:4</td><td>Main 4:4:4 Still Picture (Main 4:4:4)</td><td>Main 4:4:4 10</td>
     * <td>Main 4:4:4 12</td></tr>
     * </tbody>
     * </table>
     * Files of 8-bit 4:2:0 HEVC images carry the {@code heic} brand, the others the {@code heix} brand. AVC images
     * use the High profile for 8-bit monochrome or 4:2:0, High 10 for 10-bit monochrome or 4:2:0, High 4:2:2 for
     * 4:2:2 up to 10 bits, and High 4:4:4 Predictive for 4:4:4, 12 bits and lossless coding.
     */
    public OptionalInt bitDepth() {
        return bitDepth;
    }

    /**
     * {@return the color description RGB pictures are converted with and the file signals for them;
     * {@link ColorInfo#JPEG} by default}
     *
     * <p>Planar pictures keep their own description. The YCgCo-R matrices ({@link MatrixCoefficients#YCGCO_RE},
     * {@link MatrixCoefficients#YCGCO_RO}) cannot be used, and the identity matrix only with 4:4:4 chroma: a
     * {@link #chromaFormat()} of 4:4:4, or {@link #lossless()} with automatic chroma, which codes RGB pictures with
     * it whatever the matrix of this description.
     */
    public ColorInfo color() {
        return color;
    }

    /**
     * {@return the ICC profile the file embeds, or empty for none; empty by default}
     */
    public Optional<ColorProfile> colorProfile() {
        return Optional.ofNullable(colorProfile);
    }

    /**
     * {@return the display orientation the file signals with its rotation and mirroring properties;
     * {@link Orientation#NORMAL} by default}
     */
    public Orientation orientation() {
        return orientation;
    }

    /**
     * {@return a copy of the Exif metadata the file embeds, or empty for none; empty by default}
     */
    public Optional<byte[]> exif() {
        return Optional.ofNullable(exif).map(byte[]::clone);
    }

    /**
     * {@return a copy of the XMP metadata the file embeds, or empty for none; empty by default}
     */
    public Optional<byte[]> xmp() {
        return Optional.ofNullable(xmp).map(byte[]::clone);
    }

    /**
     * {@return whether the color of a transparent picture is stored premultiplied by its alpha; {@code false}
     * by default}
     */
    public boolean premultipliedAlpha() {
        return premultipliedAlpha;
    }

    /**
     * {@return the side of the images an image grid splits the picture into, an even number from 64 to 5970,
     * or empty for automatic; empty by default}
     *
     * <p>Automatic splits only the pictures that exceed the picture size of HEVC level 5.1 (8912896 samples, or
     * a side longer than 8444), the largest that common hardware decoders accept, into images of 512 by 512.
     */
    public OptionalInt gridTileSize() {
        return gridTileSize;
    }

    /**
     * {@return the thread count, at least 0; 0 by default}
     *
     * <p>0 encodes on the module's shared pool, 1 on the calling thread only, and a larger value caps the
     * threads of the shared pool one picture uses. The file does not depend on it.
     */
    public int threads() {
        return threads;
    }

    /**
     * {@return the allocation limits pictures are checked against; {@link MediaLimits#DEFAULT} by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the number of times an animation plays, at least 0, 0 meaning forever; 0 by default}
     */
    public int loopCount() {
        return loopCount;
    }

    /**
     * {@return whether the frames of an animation after the first predict from earlier and later frames;
     * {@code true} by default}
     *
     * <p>Predicted frames form groups of P and B pictures between IDR pictures, at most 60 frames apart, so
     * the samples of the sequence are reordered; AVC sequences hold P pictures only, so that the samples of their
     * color and alpha tracks keep the same order. Otherwise every frame is an independent IDR picture.
     */
    public boolean interFrames() {
        return interFrames;
    }

    /**
     * {@return whether the images are coded losslessly; {@code false} by default}
     *
     * <p>Lossless HEVC images code every block with {@code cu_transquant_bypass_flag}, and lossless AVC images
     * with {@code qpprime_y_zero_transform_bypass_flag}, so a decoder reconstructs exactly the samples the encoder
     * coded. Unless a {@linkplain #chromaFormat() chroma format} is set, RGB pictures are coded as 4:4:4 with the
     * identity matrix and full range, G, B and R becoming the Y, Cb and Cr planes, with the primaries and transfer
     * of {@link #color()}, and planar pictures keep their own chroma format (4:4:0 becomes 4:4:4, and monochrome
     * 4:2:0 with neutral chroma) and color description; alpha is lossless too. The samples are exactly those of the
     * picture at the coded {@linkplain #bitDepth() bit depth}: a picture deeper than the coded depth, such as a 16-bit
     * RGB picture coded at 10 bits, is first rescaled to it.
     */
    public boolean lossless() {
        return lossless;
    }

    /**
     * {@return the video coding of the images; {@link HeicCodec#HEVC} by default}
     *
     * <p>{@link HeicCodec#AVC} codes the same images, grids, alpha, thumbnails, auxiliary images, gain maps and
     * animations as {@code avc1} items and tracks.
     */
    public HeicCodec codec() {
        return codec;
    }

    /**
     * {@return the chroma format of the coded images, or empty for automatic; empty by default}
     *
     * <p>Automatic codes lossy images as 4:2:0, and lossless images as 4:4:4 for RGB pictures and in their own chroma
     * format for planar pictures (monochrome as 4:2:0 with neutral chroma). Otherwise every picture is converted
     * to the format: RGB pictures with the {@link #color()} description, planar pictures by resampling their chroma.
     * {@link ChromaFormat#MONOCHROME} codes the luma (or the gray of an RGB picture) alone, and
     * {@link ChromaFormat#YUV440} has no HEVC or AVC chroma format. The identity matrix needs 4:4:4.
     */
    public Optional<ChromaFormat> chromaFormat() {
        return Optional.ofNullable(chromaFormat);
    }

    /**
     * {@return a copy of the largest side of each thumbnail of a still picture, in pixels; none by default}
     *
     * <p>Each size adds a thumbnail item ({@code thmb} reference, ISO/IEC 23008-12 6.4.6): the picture scaled down
     * with an area filter until its larger side is that size, coded with these options as one image (with its own
     * alpha image when the picture has alpha), with the color and orientation of the picture. A size not smaller than
     * the picture's larger side adds no thumbnail. Decoders pick one under a reduced-size hint.
     */
    public int[] thumbnailSizes() {
        return thumbnailSizes.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HeicEncoderOptions that
                && quality == that.quality
                && alphaQuality == that.alphaQuality
                && speed == that.speed
                && bitDepth.equals(that.bitDepth)
                && color.equals(that.color)
                && Objects.equals(colorProfile, that.colorProfile)
                && orientation == that.orientation
                && Arrays.equals(exif, that.exif)
                && Arrays.equals(xmp, that.xmp)
                && premultipliedAlpha == that.premultipliedAlpha
                && gridTileSize.equals(that.gridTileSize)
                && threads == that.threads
                && limits.equals(that.limits)
                && loopCount == that.loopCount
                && interFrames == that.interFrames
                && lossless == that.lossless
                && codec == that.codec
                && chromaFormat == that.chromaFormat
                && Arrays.equals(thumbnailSizes, that.thumbnailSizes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(quality, alphaQuality, speed, bitDepth, color, colorProfile, orientation,
                Arrays.hashCode(exif), Arrays.hashCode(xmp), premultipliedAlpha, gridTileSize, threads, limits,
                loopCount, interFrames, lossless, codec, chromaFormat, Arrays.hashCode(thumbnailSizes));
    }

    @Override
    public String toString() {
        return "HeicEncoderOptions[quality=" + quality + ", alphaQuality=" + alphaQuality + ", speed=" + speed
                + ", bitDepth=" + (bitDepth.isEmpty() ? "auto" : bitDepth.getAsInt()) + ", color=" + color
                + (colorProfile == null ? "" : ", colorProfile=" + colorProfile.description().orElse("unnamed"))
                + ", orientation=" + orientation + (exif == null ? "" : ", exif=" + exif.length + " bytes")
                + (xmp == null ? "" : ", xmp=" + xmp.length + " bytes") + ", premultipliedAlpha=" + premultipliedAlpha
                + ", gridTileSize=" + (gridTileSize.isEmpty() ? "auto" : gridTileSize.getAsInt()) + ", threads="
                + threads + ", limits=" + limits + ", loopCount=" + loopCount + ", interFrames=" + interFrames
                + ", lossless=" + lossless + ", codec=" + codec + ", chromaFormat="
                + (chromaFormat == null ? "auto" : chromaFormat) + ", thumbnailSizes=" + Arrays.toString(thumbnailSizes)
                + "]";
    }

    /**
     * A builder of {@link HeicEncoderOptions}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the ranges. Instances are not thread-safe.
     */
    public static final class Builder {
        private int quality = DEFAULT_QUALITY;

        private int alphaQuality = 100;

        private HevcEncoderSpeed speed = HevcEncoderSpeed.BALANCED;

        private OptionalInt bitDepth = OptionalInt.empty();

        private ColorInfo color = ColorInfo.JPEG;

        private ColorProfile colorProfile;

        private Orientation orientation = Orientation.NORMAL;

        private byte[] exif;

        private byte[] xmp;

        private boolean premultipliedAlpha;

        private OptionalInt gridTileSize = OptionalInt.empty();

        private int threads;

        private MediaLimits limits = MediaLimits.DEFAULT;

        private int loopCount;

        private boolean interFrames = true;

        private boolean lossless;

        private HeicCodec codec = HeicCodec.HEVC;

        private ChromaFormat chromaFormat;

        private int[] thumbnailSizes = new int[0];

        private Builder() {
        }

        private Builder(HeicEncoderOptions o) {
            this.quality = o.quality;
            this.alphaQuality = o.alphaQuality;
            this.speed = o.speed;
            this.bitDepth = o.bitDepth;
            this.color = o.color;
            this.colorProfile = o.colorProfile;
            this.orientation = o.orientation;
            this.exif = o.exif;
            this.xmp = o.xmp;
            this.premultipliedAlpha = o.premultipliedAlpha;
            this.gridTileSize = o.gridTileSize;
            this.threads = o.threads;
            this.limits = o.limits;
            this.loopCount = o.loopCount;
            this.interFrames = o.interFrames;
            this.lossless = o.lossless;
            this.codec = o.codec;
            this.chromaFormat = o.chromaFormat;
            this.thumbnailSizes = o.thumbnailSizes;
        }

        /**
         * Sets the quality; see {@link HeicEncoderOptions#quality()}.
         *
         * @param quality the value
         * @return this builder
         */
        public Builder quality(int quality) {
            this.quality = quality;
            return this;
        }

        /**
         * Sets the alpha quality; see {@link HeicEncoderOptions#alphaQuality()}.
         *
         * @param alphaQuality the value
         * @return this builder
         */
        public Builder alphaQuality(int alphaQuality) {
            this.alphaQuality = alphaQuality;
            return this;
        }

        /**
         * Sets the speed; see {@link HeicEncoderOptions#speed()}.
         *
         * @param speed the value
         * @return this builder
         */
        public Builder speed(HevcEncoderSpeed speed) {
            this.speed = Objects.requireNonNull(speed, "speed");
            return this;
        }

        /**
         * Sets the bit depth; see {@link HeicEncoderOptions#bitDepth()}.
         *
         * @param bitDepth the value
         * @return this builder
         */
        public Builder bitDepth(int bitDepth) {
            this.bitDepth = OptionalInt.of(bitDepth);
            return this;
        }

        /**
         * Codes at the bit depth chosen from the picture; see {@link HeicEncoderOptions#bitDepth()}.
         *
         * @return this builder
         */
        public Builder automaticBitDepth() {
            this.bitDepth = OptionalInt.empty();
            return this;
        }

        /**
         * Sets the color description of RGB pictures; see {@link HeicEncoderOptions#color()}.
         *
         * @param color the value
         * @return this builder
         */
        public Builder color(ColorInfo color) {
            this.color = Objects.requireNonNull(color, "color");
            return this;
        }

        /**
         * Sets the ICC profile; see {@link HeicEncoderOptions#colorProfile()}.
         *
         * @param colorProfile the value
         * @return this builder
         */
        public Builder colorProfile(ColorProfile colorProfile) {
            this.colorProfile = Objects.requireNonNull(colorProfile, "colorProfile");
            return this;
        }

        /**
         * Embeds no ICC profile; see {@link HeicEncoderOptions#colorProfile()}.
         *
         * @return this builder
         */
        public Builder noColorProfile() {
            this.colorProfile = null;
            return this;
        }

        /**
         * Sets the display orientation; see {@link HeicEncoderOptions#orientation()}.
         *
         * @param orientation the value
         * @return this builder
         */
        public Builder orientation(Orientation orientation) {
            this.orientation = Objects.requireNonNull(orientation, "orientation");
            return this;
        }

        /**
         * Sets the Exif metadata; see {@link HeicEncoderOptions#exif()}.
         *
         * @param exif the value, copied
         * @return this builder
         */
        public Builder exif(byte[] exif) {
            this.exif = exif.clone();
            return this;
        }

        /**
         * Embeds no Exif metadata; see {@link HeicEncoderOptions#exif()}.
         *
         * @return this builder
         */
        public Builder noExif() {
            this.exif = null;
            return this;
        }

        /**
         * Sets the XMP metadata; see {@link HeicEncoderOptions#xmp()}.
         *
         * @param xmp the value, copied
         * @return this builder
         */
        public Builder xmp(byte[] xmp) {
            this.xmp = xmp.clone();
            return this;
        }

        /**
         * Embeds no XMP metadata; see {@link HeicEncoderOptions#xmp()}.
         *
         * @return this builder
         */
        public Builder noXmp() {
            this.xmp = null;
            return this;
        }

        /**
         * Embeds neither Exif nor XMP metadata; see {@link HeicEncoderOptions#exif()} and
         * {@link HeicEncoderOptions#xmp()}.
         *
         * @return this builder
         */
        public Builder noMetadata() {
            this.exif = null;
            this.xmp = null;
            return this;
        }

        /**
         * Sets whether color is premultiplied by alpha; see {@link HeicEncoderOptions#premultipliedAlpha()}.
         *
         * @param premultipliedAlpha the value
         * @return this builder
         */
        public Builder premultipliedAlpha(boolean premultipliedAlpha) {
            this.premultipliedAlpha = premultipliedAlpha;
            return this;
        }

        /**
         * Sets the side of the images of a grid; see {@link HeicEncoderOptions#gridTileSize()}.
         *
         * @param gridTileSize the value
         * @return this builder
         */
        public Builder gridTileSize(int gridTileSize) {
            this.gridTileSize = OptionalInt.of(gridTileSize);
            return this;
        }

        /**
         * Splits only very large pictures into an image grid; see {@link HeicEncoderOptions#gridTileSize()}.
         *
         * @return this builder
         */
        public Builder automaticGridTileSize() {
            this.gridTileSize = OptionalInt.empty();
            return this;
        }

        /**
         * Sets the thread count; see {@link HeicEncoderOptions#threads()}.
         *
         * @param threads the value
         * @return this builder
         */
        public Builder threads(int threads) {
            this.threads = threads;
            return this;
        }

        /**
         * Sets the allocation limits; see {@link HeicEncoderOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the number of times an animation plays; see {@link HeicEncoderOptions#loopCount()}.
         *
         * @param loopCount the value
         * @return this builder
         */
        public Builder loopCount(int loopCount) {
            this.loopCount = loopCount;
            return this;
        }

        /**
         * Sets whether the frames of an animation after the first predict from other frames; see
         * {@link HeicEncoderOptions#interFrames()}.
         *
         * @param interFrames the value
         * @return this builder
         */
        public Builder interFrames(boolean interFrames) {
            this.interFrames = interFrames;
            return this;
        }

        /**
         * Sets whether the images are coded losslessly; see {@link HeicEncoderOptions#lossless()}.
         *
         * @param lossless the value
         * @return this builder
         */
        public Builder lossless(boolean lossless) {
            this.lossless = lossless;
            return this;
        }

        /**
         * Sets the video coding; see {@link HeicEncoderOptions#codec()}.
         *
         * @param codec the value
         * @return this builder
         */
        public Builder codec(HeicCodec codec) {
            this.codec = Objects.requireNonNull(codec, "codec");
            return this;
        }

        /**
         * Sets the chroma format; see {@link HeicEncoderOptions#chromaFormat()}.
         *
         * @param chromaFormat the value
         * @return this builder
         */
        public Builder chromaFormat(ChromaFormat chromaFormat) {
            this.chromaFormat = Objects.requireNonNull(chromaFormat, "chromaFormat");
            return this;
        }

        /**
         * Codes the chroma format chosen from the picture and the losslessness; see
         * {@link HeicEncoderOptions#chromaFormat()}.
         *
         * @return this builder
         */
        public Builder automaticChromaFormat() {
            this.chromaFormat = null;
            return this;
        }

        /**
         * Sets the largest side of each thumbnail, replacing any set before; see
         * {@link HeicEncoderOptions#thumbnailSizes()}.
         *
         * @param sizes the values, none for no thumbnail
         * @return this builder
         */
        public Builder thumbnails(int... sizes) {
            this.thumbnailSizes = Objects.requireNonNull(sizes, "sizes").clone();
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the quality or the alpha quality is not in [0, 100], the bit depth
         * is not 8, 10 or 12, the chroma format is 4:4:0, the grid image side is not an even number in [64, 5970],
         * the thread count is negative, the loop count is negative, a thumbnail size is not positive, or the color
         * description uses a YCgCo-R matrix, or the identity matrix with a chroma format other than 4:4:4 or, for
         * automatic chroma, without lossless coding
         */
        public HeicEncoderOptions build() {
            Checks.inRange("quality", quality, 0, 100);
            Checks.inRange("alpha quality", alphaQuality, 0, 100);
            if (bitDepth.isPresent() && bitDepth.getAsInt() != 8 && bitDepth.getAsInt() != 10
                    && bitDepth.getAsInt() != 12) {
                throw new IllegalArgumentException("bit depth " + bitDepth.getAsInt() + " is not 8, 10 or 12");
            }
            if (chromaFormat == ChromaFormat.YUV440) {
                throw new IllegalArgumentException("4:4:0 chroma is not an HEVC or AVC chroma format");
            }
            for (var size : thumbnailSizes) {
                Checks.positive("thumbnail size", size);
            }
            if (gridTileSize.isPresent()) {
                var side = Checks.inRange("grid image side", gridTileSize.getAsInt(), 64, MAX_GRID_TILE);
                if ((side & 1) != 0) {
                    throw new IllegalArgumentException("grid image side " + side + " is not even");
                }
            }
            if (YcgcoR.applies(color.matrix())) {
                throw new IllegalArgumentException("the HEIC encoder does not code the " + color.matrix() + " matrix");
            }
            if (color.matrix() == MatrixCoefficients.IDENTITY
                    && (chromaFormat == null ? !lossless : chromaFormat != ChromaFormat.YUV444)) {
                throw new IllegalArgumentException("the identity matrix needs 4:4:4 chroma: lossless coding or a "
                        + "4:4:4 chroma format");
            }
            Checks.nonNegative("thread count", threads);
            Checks.nonNegative("loop count", loopCount);
            return new HeicEncoderOptions(this);
        }
    }
}

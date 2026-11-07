package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.image.metadata.IptcData;
import com.github.auties00.smalt.image.ops.Dithering;
import com.github.auties00.smalt.image.ops.QuantizeOptions;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;

/**
 * Holds the settings of a {@link TiffEncoder}. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class TiffEncoderOptions {
    /**
     * The tags that the encoder writes, or that a setting other than {@link #tags()} writes.
     */
    private static final Set<Integer> RESERVED_TAGS = Set.of(254, 255, 256, 257, 258, 259, 262, 263, 264, 265, 266,
            273, 274, 277, 278, 279, 280, 281, 282, 283, 284, 288, 289, 292, 293, 296, 301, 317, 318, 320, 322, 323,
            324, 325, 330, 332, 333, 334, 336, 338, 339, 340, 341, 342, 347, 433, 512, 513, 514, 515, 517, 518, 519,
            520, 521, 529, 530, 531, 532, 700, 33723, 34377, 34665, 34675, 34853, 40965, 50674);

    /**
     * The options of {@link #defaults()}.
     */
    private static final TiffEncoderOptions DEFAULTS = new Builder().build();

    /**
     * The options of {@link #uncompressed()}.
     */
    private static final TiffEncoderOptions UNCOMPRESSED = new Builder().compression(TiffCompression.NONE)
            .predictor(TiffPredictor.NONE).build();

    /**
     * The options of {@link #deflate()}.
     */
    private static final TiffEncoderOptions DEFLATE = new Builder().compression(TiffCompression.DEFLATE).build();

    /**
     * The options of {@link #jpeg()}.
     */
    private static final TiffEncoderOptions JPEG = new Builder().compression(TiffCompression.JPEG).build();

    private final TiffCompression compression;

    private final TiffPredictor predictor;

    private final int compressionLevel;

    private final Layout layout;

    private final Depth depth;

    private final boolean planar;

    private final boolean signedSamples;

    private final ChromaFormat chromaFormat;

    private final QuantizeOptions quantizeOptions;

    private final Dithering bilevelDithering;

    /**
     * The rows per strip, or 0 to choose them (and for tiled output).
     */
    private final int rowsPerStrip;

    /**
     * The tile width, or 0 for strips.
     */
    private final int tileWidth;

    /**
     * The tile height, or 0 for strips.
     */
    private final int tileHeight;

    private final boolean bigEndian;

    private final boolean bigTiff;

    private final PixelDensity density;

    private final Orientation orientation;

    private final ColorProfile colorProfile;

    private final ExifData exif;

    private final XmpPacket xmp;

    private final IptcData iptc;

    private final JpegEncoderOptions jpegOptions;

    private final GeoTiff geoTiff;

    private final List<TiffTag> tags;

    /**
     * The number of reduced-resolution levels, or -1 for the automatic number.
     */
    private final int overviews;

    private final OverviewPlacement overviewPlacement;

    private final ResizeFilter overviewFilter;

    private final boolean cloudOptimized;

    /**
     * The ICC bytes of {@link #colorProfile}, or {@code null}.
     */
    private final byte[] iccBytes;

    /**
     * Selects the samples written for each pixel.
     */
    public enum Layout {
        /**
         * Gray when every pixel is gray and RGB otherwise, with an alpha sample when some pixel
         * is not opaque.
         */
        AUTO,

        /**
         * One gray sample (black-is-zero), computed as the BT.601 luma of RGB pixels.
         */
        GRAY,

        /**
         * One gray sample and an unassociated alpha sample.
         */
        GRAY_ALPHA,

        /**
         * Red, green and blue samples.
         */
        RGB,

        /**
         * Red, green, blue and an unassociated alpha sample.
         */
        RGBA,

        /**
         * Cyan, magenta, yellow and black samples ({@code PhotometricInterpretation} 5, {@code InkSet} 1).
         *
         * <p>RGB pixels are separated without color management: black is
         * {@code max - max(R, G, B)}, and each other ink is the smallest value that
         * {@link com.github.auties00.smalt.image.ops.ImageOps#toRgba(com.github.auties00.smalt.image.Picture)}
         * turns back into exactly the RGB value, so decoding the page restores the pixels. A CMYK
         * channel picture is written as stored.
         */
        CMYK,

        /**
         * The {@link #CMYK} samples and an unassociated alpha sample.
         */
        CMYK_ALPHA,

        /**
         * One palette index per pixel ({@code PhotometricInterpretation} 3) with a {@code ColorMap},
         * of 1, 2, 4 or 8 bits, the fewest that index the palette.
         *
         * <p>The palette is built from the opaque colors by
         * {@link com.github.auties00.smalt.image.ops.ImageQuantization} with
         * {@link TiffEncoderOptions#quantizeOptions()}: exact when the picture has few enough colors,
         * quantized otherwise. Alpha is not kept: a translucent pixel takes the palette entry of its
         * color.
         */
        PALETTE,

        /**
         * One bit per pixel, white-is-zero ({@code PhotometricInterpretation} 0, so that a 0 bit is
         * white, as fax documents store it): a pixel is black when its BT.601 luma is below
         * 128, or as {@link TiffEncoderOptions#bilevelDithering()} decides. Alpha is not kept.
         */
        BILEVEL,

        /**
         * Y'CbCr samples ({@code PhotometricInterpretation} 6), with the chroma subsampling of
         * {@link TiffEncoderOptions#chromaFormat()}.
         *
         * <p>RGB pixels are converted to full-range BT.601 Y'CbCr, each subsampled chroma sample being
         * the average of the pixels it covers; an 8-bit Y'CbCr picture whose matrix has fixed
         * coefficients (BT.601, BT.709, BT.2020 and the like) keeps its matrix and range, recorded in
         * {@code YCbCrCoefficients} and {@code ReferenceBlackWhite}, so its samples are written as
         * stored when its chroma layout is the requested one. Interleaved subsampled samples are
         * written as TIFF data units. Alpha is not kept, and the samples have 8 bits.
         */
        YCBCR,

        /**
         * CIE L*a*b* samples ({@code PhotometricInterpretation} 8) relative to the CIE D65 white point,
         * which the {@code WhitePoint} tag records, of 8 or 16 bits.
         *
         * <p>The pixels are read as sRGB: the IEC 61966-2-1 transfer function is undone, the linear values
         * become CIE XYZ through the sRGB primaries, and XYZ becomes L*a*b* by the CIE 15 formulas, white
         * having {@code L* = 100}. {@code L*} is stored as {@code round(L* * (2^n - 1) / 100)}, and
         * {@code a*} and {@code b*} as two's complement integers of {@code round(a*)} at 8 bits and
         * {@code round(256 * a*)} at 16 bits, clamped to their range, as TIFF 6.0 section 23 encodes them.
         * Alpha is not kept. {@link Depth#AUTO} gives 16 bits to pictures of more than 8 bits per sample.
         */
        LAB
    }

    /**
     * Selects the bits per sample.
     */
    public enum Depth {
        /**
         * The depth of the picture: 32-bit floating point for floating-point channel pictures, 16
         * bits for other pictures of more than 8 bits per sample (10-bit Y'CbCr, for example), 8 bits
         * otherwise.
         */
        AUTO,

        /**
         * 8 bits per sample; 16-bit pictures are reduced with exact rounding.
         */
        EIGHT,

        /**
         * 16 bits per sample; 8-bit pictures are widened exactly ({@code v * 257}).
         */
        SIXTEEN,

        /**
         * 32-bit IEEE floating-point samples ({@code SampleFormat} 3), integer samples becoming
         * {@code v / 255} or {@code v / 65535}, as
         * {@link com.github.auties00.smalt.image.ops.ImageOps#toChannelFloat(com.github.auties00.smalt.image.Picture)}
         * converts them.
         */
        FLOAT,

        /**
         * 32-bit unsigned integers; 8- and 16-bit samples are widened exactly ({@code v * 16843009} and
         * {@code v * 65537}), floating-point samples scaled from 0..1 as for {@link #SIXTEEN} and then
         * widened.
         */
        THIRTY_TWO,

        /**
         * 16-bit IEEE half-precision floating-point samples ({@code SampleFormat} 3), the {@link #FLOAT}
         * values rounded to the nearest half.
         */
        HALF_FLOAT,

        /**
         * 64-bit IEEE double-precision floating-point samples ({@code SampleFormat} 3), the {@link #FLOAT}
         * values widened exactly.
         */
        DOUBLE
    }

    /**
     * Selects where the reduced-resolution levels of a page ({@link TiffEncoderOptions#overviews()}) are
     * written.
     */
    public enum OverviewPlacement {
        /**
         * In directories that the page's {@code SubIFDs} tag (330) lists, so that the main chain holds
         * the pages only, as TIFF Technical Note 1 and Adobe's pyramidal TIFF write them.
         */
        SUB_IFDS,

        /**
         * In the main chain, each level the directory after the page or the larger level, as GDAL and
         * Cloud Optimized GeoTIFF write them; readers that do not check {@code NewSubfileType} count the
         * levels as pages.
         */
        MAIN_CHAIN
    }

    private TiffEncoderOptions(Builder builder) {
        this.compression = builder.compression;
        this.predictor = builder.predictor;
        this.compressionLevel = builder.compressionLevel;
        this.layout = builder.layout;
        this.depth = builder.depth;
        this.planar = builder.planar;
        this.signedSamples = builder.signedSamples;
        this.chromaFormat = builder.chromaFormat;
        this.quantizeOptions = builder.quantizeOptions;
        this.bilevelDithering = builder.bilevelDithering;
        var cogTiles = builder.cloudOptimized && builder.tileWidth == 0;
        this.rowsPerStrip = builder.cloudOptimized ? 0 : builder.rowsPerStrip;
        this.tileWidth = cogTiles ? 512 : builder.tileWidth;
        this.tileHeight = cogTiles ? 512 : builder.tileHeight;
        this.bigEndian = builder.bigEndian;
        this.bigTiff = builder.bigTiff;
        this.density = builder.density;
        this.orientation = builder.orientation;
        this.colorProfile = builder.colorProfile;
        this.exif = builder.exif;
        this.xmp = builder.xmp;
        this.iptc = builder.iptc;
        this.jpegOptions = builder.jpegOptions;
        this.geoTiff = builder.geoTiff;
        this.tags = List.copyOf(builder.tags.values());
        this.overviews = builder.cloudOptimized && builder.overviews == 0 ? -1 : builder.overviews;
        this.overviewPlacement = builder.overviewPlacement;
        this.overviewFilter = builder.overviewFilter;
        this.cloudOptimized = builder.cloudOptimized;
        this.iccBytes = builder.colorProfile == null ? null : builder.colorProfile.toByteArray();
    }

    /**
     * Returns LZW compression with the horizontal predictor, automatic layout and depth, strips
     * of about 64 KiB, little-endian classic TIFF: lossless, compact and readable by every TIFF
     * reader.
     *
     * @return the default options
     */
    public static TiffEncoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the {@link #defaults()} without compression, the fastest to write and read.
     *
     * @return uncompressed options
     */
    public static TiffEncoderOptions uncompressed() {
        return UNCOMPRESSED;
    }

    /**
     * Returns the {@link #defaults()} with Deflate at level 6 instead of LZW, usually smaller.
     *
     * @return Deflate options
     */
    public static TiffEncoderOptions deflate() {
        return DEFLATE;
    }

    /**
     * Returns the {@link #defaults()} with JPEG compression (TIFF Technical Note 2) at the
     * {@link JpegEncoderOptions#defaults()}: lossy, for photographs.
     *
     * @return JPEG options
     */
    public static TiffEncoderOptions jpeg() {
        return JPEG;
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
     * {@return the compression scheme: {@link TiffCompression#NONE}, {@link TiffCompression#PACKBITS},
     * {@link TiffCompression#LZW}, {@link TiffCompression#DEFLATE} or {@link TiffCompression#JPEG}; {@code LZW} by
     * default}
     *
     * <p>The first four are lossless, so they decide only the size and the compatibility of the file.
     * {@code JPEG} codes each strip or tile as an abbreviated JPEG stream
     * under {@link #jpegOptions()}, the quantization tables (and the Huffman tables, unless they are
     * optimized per strip or tile) shared in the {@code JPEGTables} tag; it holds 8-bit gray or
     * Y'CbCr samples, a color page being written as Y'CbCr with the subsampling of the JPEG
     * options, so it takes the {@code AUTO}, {@code GRAY}, {@code RGB} and {@code YCBCR} layouts at
     * 8 bits, without alpha. Under a JPEG precision of 12 bits (16-bit samples coded at 12, {@code BitsPerSample}
     * 12), the {@link JpegEncoderOptions.ColorSpace#RGB} color space (an RGB page whose components are R, G and B)
     * or the {@link JpegEncoderOptions.ColorSpace#CMYK} one (a {@code CMYK} page whose components are the ink
     * amounts as TIFF stores them), each strip or tile is instead a complete JPEG stream carrying its own tables,
     * without application segments, as TIFF Technical Note 2 allows and libtiff writes. JPEG writes interleaved
     * samples only.
     */
    public TiffCompression compression() {
        return compression;
    }

    /**
     * {@return the predictor, applied only with LZW and Deflate; {@link TiffPredictor#HORIZONTAL}
     * by default}
     *
     * <p>{@code HORIZONTAL} differences the integer samples of 8 bits or more of every layout but
     * {@link Layout#PALETTE} and subsampled {@link Layout#YCBCR}; {@code FLOATING_POINT} differences
     * the byte planes of floating-point samples. A predictor that does not fit the samples of a page
     * is not applied to it.
     */
    public TiffPredictor predictor() {
        return predictor;
    }

    /**
     * {@return the Deflate compression level, from 1 (fastest) to 9 (smallest); 6 by default}
     */
    public int compressionLevel() {
        return compressionLevel;
    }

    /**
     * {@return the sample layout; {@link Layout#AUTO} by default}
     *
     * <p>A channel picture keeps its own channels under {@code AUTO} and under the layout whose
     * channels are exactly its own ({@link Layout#CMYK} for a CMYK picture, {@link Layout#RGB} for an
     * RGB one, and so on); any other layout converts it first.
     */
    public Layout layout() {
        return layout;
    }

    /**
     * {@return the sample depth; {@link Depth#AUTO} by default}
     *
     * <p>The {@link Layout#PALETTE}, {@link Layout#BILEVEL} and {@link Layout#YCBCR} layouts fix their
     * own depth and take {@code AUTO} or, for {@code YCBCR}, {@code EIGHT}.
     */
    public Depth depth() {
        return depth;
    }

    /**
     * {@return whether the samples are written in separate planes ({@code PlanarConfiguration} 2),
     * one series of strips or tiles per sample, rather than interleaved; {@code false} by default}
     *
     * <p>Subsampled Cb and Cr planes are written at their reduced size, each strip or tile of them
     * covering the pixels of the matching luma strip or tile. A page of one sample is written
     * interleaved, which is the same data. Only the lossless byte-oriented compressions write
     * separate planes.
     */
    public boolean isPlanar() {
        return planar;
    }

    /**
     * {@return whether integer samples are written as two's complement signed integers
     * ({@code SampleFormat} 2); {@code false} by default}
     *
     * <p>A sample {@code v} of {@code n} bits is stored as {@code v - 2^(n-1)}, so that the midpoint of the
     * unsigned range becomes zero; {@link TiffDecoder} adds the offset back, restoring the samples. It
     * applies to the gray, RGB and CMYK layouts (and their alpha forms) at 8, 16 or 32 bits, under the
     * lossless byte-oriented compressions only.
     */
    public boolean isSignedSamples() {
        return signedSamples;
    }

    /**
     * {@return the chroma subsampling of {@link Layout#YCBCR} pages without JPEG compression:
     * {@link ChromaFormat#YUV420} (the TIFF default), {@link ChromaFormat#YUV422} or
     * {@link ChromaFormat#YUV444}; {@code YUV420} by default}
     *
     * <p>JPEG pages take the subsampling of {@link #jpegOptions()} instead.
     */
    public ChromaFormat chromaFormat() {
        return chromaFormat;
    }

    /**
     * {@return the settings that build the palette of {@link Layout#PALETTE} pages;
     * {@link QuantizeOptions#defaults()} by default}
     *
     * <p>The alpha threshold is not used, since palette pages keep no alpha.
     */
    public QuantizeOptions quantizeOptions() {
        return quantizeOptions;
    }

    /**
     * {@return how {@link Layout#BILEVEL} pages turn the luma of each pixel into black or white;
     * {@link Dithering#NONE} by default}
     *
     * <p>{@code NONE} thresholds the luma at 128; {@code ORDERED} adds an 8x8 Bayer threshold
     * matrix first; {@code FLOYD_STEINBERG} and {@code SIERRA} diffuse each pixel's error to its
     * unvisited neighbors in serpentine order, with the weights their constants describe. A picture
     * whose pixels are all black or white comes out unchanged whatever the dithering.
     */
    public Dithering bilevelDithering() {
        return bilevelDithering;
    }

    /**
     * {@return the rows per strip, at least 1, or empty to choose strips of about 64 KiB and for tiled output;
     * empty by default}
     *
     * <p>Under {@link TiffCompression#JPEG} the rows are a multiple of 8 times the vertical chroma
     * subsampling of {@link #jpegOptions()} (8 for the {@link Layout#GRAY} layout), and for
     * subsampled {@link Layout#YCBCR} pages a multiple of the vertical subsampling; automatic strips
     * are rounded down to such a multiple.
     */
    public OptionalInt rowsPerStrip() {
        return rowsPerStrip == 0 ? OptionalInt.empty() : OptionalInt.of(rowsPerStrip);
    }

    /**
     * {@return the tile width, a positive multiple of 16, or empty for output in strips; empty by
     * default}
     */
    public OptionalInt tileWidth() {
        return tileWidth == 0 ? OptionalInt.empty() : OptionalInt.of(tileWidth);
    }

    /**
     * {@return the tile height, a positive multiple of 16, or empty for output in strips; empty by
     * default}
     */
    public OptionalInt tileHeight() {
        return tileHeight == 0 ? OptionalInt.empty() : OptionalInt.of(tileHeight);
    }

    /**
     * {@return whether the file is written big-endian ({@code MM}) rather than little-endian
     * ({@code II}); {@code false} by default}
     */
    public boolean isBigEndian() {
        return bigEndian;
    }

    /**
     * {@return whether the file is written as a BigTIFF, whose 64-bit offsets allow files over
     * 4 GiB; {@code false} by default}
     */
    public boolean isBigTiff() {
        return bigTiff;
    }

    /**
     * {@return the pixel density of every page, written in its {@code XResolution}, {@code YResolution} and
     * {@code ResolutionUnit} fields, or empty to take them from {@link #exif()} or, without them there, to
     * write 72 dots per inch; empty by default}
     *
     * <p>Dots per inch are written with {@code ResolutionUnit} 2, dots per centimeter with 3, dots per meter
     * converted to dots per centimeter, and an aspect ratio with 1 (no absolute unit). Each value is written as
     * a continued-fraction approximation of two 32-bit unsigned terms, exact for integers and for fractions
     * whose terms fit.
     */
    public Optional<PixelDensity> density() {
        return Optional.ofNullable(density);
    }

    /**
     * {@return the display orientation of every page, written in the {@code Orientation} tag, or
     * empty to take it from {@link #exif()} or, without one there, to write none (which reads as
     * {@link Orientation#NORMAL}); empty by default}
     *
     * <p>The pixels are written as given; the tag tells readers how to display them.
     */
    public Optional<Orientation> orientation() {
        return Optional.ofNullable(orientation);
    }

    /**
     * {@return the ICC profile embedded in every page, or empty when none is embedded; empty by
     * default}
     *
     * <p>The profile tells readers which color space the pixels are in; it does not convert them.
     * Its ICC bytes are written unchanged; a high-dynamic-range profile is written in its ICC form,
     * whose {@code cicp} tag carries its PQ or HLG code points.
     */
    public Optional<ColorProfile> colorProfile() {
        return Optional.ofNullable(colorProfile);
    }

    /**
     * {@return the EXIF metadata of every page, or empty for none; empty by default}
     *
     * <p>Its Exif, GPS and interoperability directories are written as sub-directories of the
     * page, and the descriptive entries of its first directory ({@code Make}, {@code Model},
     * {@code DateTime}, {@code Artist}, {@code Copyright} and the like) in the page's directory.
     * Entries that describe the image structure, which the encoder writes itself, are left out,
     * except that the orientation and resolution entries apply when {@link #orientation()} and
     * {@link #density()} are empty. The thumbnail is not written, since a TIFF page cannot hold
     * one.
     */
    public Optional<ExifData> exif() {
        return Optional.ofNullable(exif);
    }

    /**
     * {@return the XMP packet of every page, written in its {@code XMLPacket} tag (700), or empty
     * for none; empty by default}
     */
    public Optional<XmpPacket> xmp() {
        return Optional.ofNullable(xmp);
    }

    /**
     * {@return the IPTC-IIM metadata of every page, written in its {@code IPTC-NAA} tag (33723), or
     * empty for none; empty by default}
     */
    public Optional<IptcData> iptc() {
        return Optional.ofNullable(iptc);
    }

    /**
     * {@return the JPEG settings of each strip or tile when the compression is
     * {@link TiffCompression#JPEG}; {@link JpegEncoderOptions#defaults()} by default}
     *
     * <p>The quality, the chroma subsampling ({@link ChromaFormat#MONOCHROME} writing gray pages),
     * the color space ({@link JpegEncoderOptions.ColorSpace#YCBCR}, {@link JpegEncoderOptions.ColorSpace#RGB}
     * or {@link JpegEncoderOptions.ColorSpace#CMYK}), the precision (8 or 12 bits), the Huffman optimization and
     * the restart interval apply; the color profile, the metadata and the JFIF density are ignored, since the
     * page's profile is {@link #colorProfile()} and its density {@link #density()}. The other settings must keep
     * their defaults: the pages are baseline or, at 12 bits, extended sequential.
     */
    public JpegEncoderOptions jpegOptions() {
        return jpegOptions;
    }

    /**
     * {@return the georeferencing of every page, written in its GeoTIFF tags (33550, 33922, 34264 and
     * 34735 to 34737), or empty for none; empty by default}
     *
     * <p>The tags are laid out as GeoTIFF 1.1 lays them out (see {@link GeoTiff}); the reduced-resolution
     * levels of a page carry none, as GDAL writes them.
     */
    public Optional<GeoTiff> geoTiff() {
        return Optional.ofNullable(geoTiff);
    }

    /**
     * {@return the extra entries written in the directory of every page, in ascending tag order; none by
     * default}
     *
     * <p>An entry replaces one of the same tag that {@link #exif()} would write in the page's directory.
     * The tags that describe the image data, that the encoder writes itself or that another setting
     * writes ({@link #xmp()}, {@link #iptc()}, {@link #colorProfile()}, {@link #geoTiff()}, the EXIF and GPS
     * pointers) cannot be given, nor can entries of the 64-bit BigTIFF types in a classic file. The
     * reduced-resolution levels of a page carry none.
     */
    public List<TiffTag> tags() {
        return tags;
    }

    /**
     * {@return the number of reduced-resolution levels written with every page, or empty for the
     * automatic number; 0 by default}
     *
     * <p>Each level halves the size of the level above it, rounding up, and is resampled from it with
     * {@link #overviewFilter()}; it has the layout, depth, compression and strips or tiles of the page, and
     * {@code NewSubfileType} 1, and is placed as {@link #overviewPlacement()} says. The automatic number
     * stops at the first level that fits in one tile, or within 256 by 256 pixels for strips. A level is
     * never smaller than one pixel per side, and the levels stop once both sides are one pixel. Under
     * {@link Layout#PALETTE} each level has a palette of its own; under {@link Layout#BILEVEL} each is
     * thresholded or dithered from the resampled gray.
     */
    public OptionalInt overviews() {
        return overviews < 0 ? OptionalInt.empty() : OptionalInt.of(overviews);
    }

    /**
     * {@return where reduced-resolution levels are written; {@link OverviewPlacement#SUB_IFDS} by default,
     * always {@link OverviewPlacement#MAIN_CHAIN} under {@link #isCloudOptimized()}}
     */
    public OverviewPlacement overviewPlacement() {
        return cloudOptimized ? OverviewPlacement.MAIN_CHAIN : overviewPlacement;
    }

    /**
     * {@return the filter that resamples each reduced-resolution level from the level above it;
     * {@link ResizeFilter#AREA}, an average as GDAL's {@code AVERAGE} resampling, by default}
     */
    public ResizeFilter overviewFilter() {
        return overviewFilter;
    }

    /**
     * {@return whether the file is a Cloud Optimized GeoTIFF; {@code false} by default}
     *
     * <p>A cloud-optimized file has one page, in tiles, with its reduced-resolution levels in the main chain,
     * laid out as GDAL's COG driver lays it out: after the header comes the {@code GDAL_STRUCTURAL_METADATA}
     * block ({@code LAYOUT=IFDS_BEFORE_DATA}, {@code BLOCK_ORDER=ROW_MAJOR},
     * {@code BLOCK_LEADER=SIZE_AS_UINT4}, {@code BLOCK_TRAILER=LAST_4_BYTES_REPEATED},
     * {@code KNOWN_INCOMPATIBLE_EDITION=NO}), then every directory, then the tiles of the smallest level
     * first and of the page last, each level's in row-major order (plane by plane), each tile preceded by
     * its size as a 4-byte little-endian integer and followed by a copy of its last 4 bytes. A reader can
     * then fetch the directories with one request and the tiles of a region of any level with few. When
     * {@link Builder#build()} sees strips it writes 512 by 512 tiles, and when it sees no levels the automatic
     * number. {@link TiffEncoder} then takes one page.
     */
    public boolean isCloudOptimized() {
        return cloudOptimized;
    }

    /**
     * Returns the ICC bytes of the color profile without copying them.
     *
     * @return the bytes, or {@code null}
     */
    byte[] iccProfileBytes() {
        return iccBytes;
    }

    /**
     * Returns the rows per strip.
     *
     * @return the configured rows, {@code 0} when automatic or tiled
     */
    int rawRowsPerStrip() {
        return rowsPerStrip;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TiffEncoderOptions that
                && compression == that.compression && predictor == that.predictor
                && compressionLevel == that.compressionLevel && layout == that.layout && depth == that.depth
                && planar == that.planar && signedSamples == that.signedSamples && chromaFormat == that.chromaFormat
                && quantizeOptions.equals(that.quantizeOptions) && bilevelDithering == that.bilevelDithering
                && rowsPerStrip == that.rowsPerStrip && tileWidth == that.tileWidth && tileHeight == that.tileHeight
                && bigEndian == that.bigEndian && bigTiff == that.bigTiff
                && Objects.equals(density, that.density) && orientation == that.orientation
                && Objects.equals(colorProfile, that.colorProfile) && Objects.equals(exif, that.exif)
                && Objects.equals(xmp, that.xmp) && Objects.equals(iptc, that.iptc)
                && jpegOptions.equals(that.jpegOptions) && Objects.equals(geoTiff, that.geoTiff)
                && tags.equals(that.tags) && overviews == that.overviews
                && overviewPlacement == that.overviewPlacement && overviewFilter == that.overviewFilter
                && cloudOptimized == that.cloudOptimized;
    }

    @Override
    public int hashCode() {
        return Objects.hash(compression, predictor, compressionLevel, layout, depth, planar, signedSamples, chromaFormat,
                quantizeOptions, bilevelDithering, rowsPerStrip, tileWidth, tileHeight, bigEndian, bigTiff,
                density, orientation, colorProfile, exif, xmp, iptc, jpegOptions, geoTiff, tags, overviews,
                overviewPlacement, overviewFilter, cloudOptimized);
    }

    @Override
    public String toString() {
        return "TiffEncoderOptions[compression=" + compression + ", predictor=" + predictor
                + ", compressionLevel=" + compressionLevel + ", layout=" + layout + ", depth=" + depth
                + (planar ? ", planar" : "")
                + (signedSamples ? ", signedSamples" : "")
                + (layout == Layout.YCBCR ? ", chromaFormat=" + chromaFormat : "")
                + (layout == Layout.PALETTE ? ", quantizeOptions=" + quantizeOptions : "")
                + (layout == Layout.BILEVEL ? ", bilevelDithering=" + bilevelDithering : "")
                + (tileWidth > 0 ? ", tiles=" + tileWidth + "x" + tileHeight : ", rowsPerStrip=" + rowsPerStrip)
                + ", bigEndian=" + bigEndian + ", bigTiff=" + bigTiff
                + (density == null ? "" : ", density=" + density)
                + (orientation == null ? "" : ", orientation=" + orientation)
                + (colorProfile == null ? "" : ", colorProfile=" + colorProfile.description().orElse("unnamed"))
                + (exif == null ? "" : ", exif")
                + (xmp == null ? "" : ", xmp")
                + (iptc == null ? "" : ", iptc")
                + (compression == TiffCompression.JPEG ? ", jpegOptions=" + jpegOptions : "")
                + (geoTiff == null ? "" : ", geoTiff")
                + (tags.isEmpty() ? "" : ", tags=" + tags.size())
                + (overviews == 0 ? "" : ", overviews=" + (overviews < 0 ? "auto" : overviews)
                + ", overviewPlacement=" + overviewPlacement() + ", overviewFilter=" + overviewFilter)
                + (cloudOptimized ? ", cloudOptimized" : "")
                + "]";
    }

    /**
     * A builder of {@link TiffEncoderOptions}.
     *
     * <p>Setters reject only {@code null}; {@link #build()} checks the ranges and the combinations
     * of settings. Strips and tiles exclude each other: setting one drops the other. Instances are
     * not thread-safe.
     */
    public static final class Builder {
        private TiffCompression compression = TiffCompression.LZW;

        private TiffPredictor predictor = TiffPredictor.HORIZONTAL;

        private int compressionLevel = 6;

        private Layout layout = Layout.AUTO;

        private Depth depth = Depth.AUTO;

        private boolean planar;

        private boolean signedSamples;

        private ChromaFormat chromaFormat = ChromaFormat.YUV420;

        private QuantizeOptions quantizeOptions = QuantizeOptions.defaults();

        private Dithering bilevelDithering = Dithering.NONE;

        private int rowsPerStrip;

        private int tileWidth;

        private int tileHeight;

        private boolean bigEndian;

        private boolean bigTiff;

        private PixelDensity density;

        private Orientation orientation;

        private ColorProfile colorProfile;

        private ExifData exif;

        private XmpPacket xmp;

        private IptcData iptc;

        private JpegEncoderOptions jpegOptions = JpegEncoderOptions.defaults();

        private GeoTiff geoTiff;

        /**
         * The extra entries by tag number.
         */
        private final Map<Integer, TiffTag> tags = new TreeMap<>();

        private int overviews;

        private OverviewPlacement overviewPlacement = OverviewPlacement.SUB_IFDS;

        private ResizeFilter overviewFilter = ResizeFilter.AREA;

        private boolean cloudOptimized;

        /**
         * Whether {@link #strips(int)} was called last of the strip and tile settings, so that
         * {@link #build()} checks the rows it set.
         */
        private boolean stripsSet;

        /**
         * Whether {@link #tiles(int, int)} was called last of the strip and tile settings, so that
         * {@link #build()} checks the size it set.
         */
        private boolean tilesSet;

        private Builder() {
        }

        private Builder(TiffEncoderOptions options) {
            this.compression = options.compression;
            this.predictor = options.predictor;
            this.compressionLevel = options.compressionLevel;
            this.layout = options.layout;
            this.depth = options.depth;
            this.planar = options.planar;
            this.signedSamples = options.signedSamples;
            this.chromaFormat = options.chromaFormat;
            this.quantizeOptions = options.quantizeOptions;
            this.bilevelDithering = options.bilevelDithering;
            this.rowsPerStrip = options.rowsPerStrip;
            this.tileWidth = options.tileWidth;
            this.tileHeight = options.tileHeight;
            this.bigEndian = options.bigEndian;
            this.bigTiff = options.bigTiff;
            this.density = options.density;
            this.orientation = options.orientation;
            this.colorProfile = options.colorProfile;
            this.exif = options.exif;
            this.xmp = options.xmp;
            this.iptc = options.iptc;
            this.jpegOptions = options.jpegOptions;
            this.geoTiff = options.geoTiff;
            for (var tag : options.tags) {
                this.tags.put(tag.number(), tag);
            }
            this.overviews = options.overviews;
            this.overviewPlacement = options.overviewPlacement;
            this.overviewFilter = options.overviewFilter;
            this.cloudOptimized = options.cloudOptimized;
            this.stripsSet = options.rowsPerStrip > 0;
            this.tilesSet = options.tileWidth > 0;
        }

        /**
         * Sets the compression scheme; see {@link TiffEncoderOptions#compression()}.
         *
         * @param compression the value
         * @return this builder
         */
        public Builder compression(TiffCompression compression) {
            this.compression = Objects.requireNonNull(compression, "compression");
            return this;
        }

        /**
         * Sets the predictor; see {@link TiffEncoderOptions#predictor()}.
         *
         * @param predictor the value
         * @return this builder
         */
        public Builder predictor(TiffPredictor predictor) {
            this.predictor = Objects.requireNonNull(predictor, "predictor");
            return this;
        }

        /**
         * Sets the Deflate level; see {@link TiffEncoderOptions#compressionLevel()}.
         *
         * @param compressionLevel the value
         * @return this builder
         */
        public Builder compressionLevel(int compressionLevel) {
            this.compressionLevel = compressionLevel;
            return this;
        }

        /**
         * Sets the sample layout; see {@link TiffEncoderOptions#layout()}.
         *
         * @param layout the value
         * @return this builder
         */
        public Builder layout(Layout layout) {
            this.layout = Objects.requireNonNull(layout, "layout");
            return this;
        }

        /**
         * Sets the sample depth; see {@link TiffEncoderOptions#depth()}.
         *
         * @param depth the value
         * @return this builder
         */
        public Builder depth(Depth depth) {
            this.depth = Objects.requireNonNull(depth, "depth");
            return this;
        }

        /**
         * Chooses separate planes or interleaved samples; see {@link TiffEncoderOptions#isPlanar()}.
         *
         * @param planar the value
         * @return this builder
         */
        public Builder planar(boolean planar) {
            this.planar = planar;
            return this;
        }

        /**
         * Chooses signed integer samples; see {@link TiffEncoderOptions#isSignedSamples()}.
         *
         * @param signedSamples the value
         * @return this builder
         */
        public Builder signedSamples(boolean signedSamples) {
            this.signedSamples = signedSamples;
            return this;
        }

        /**
         * Sets the chroma subsampling of Y'CbCr pages; see {@link TiffEncoderOptions#chromaFormat()}.
         *
         * @param chromaFormat the value
         * @return this builder
         */
        public Builder chromaFormat(ChromaFormat chromaFormat) {
            this.chromaFormat = Objects.requireNonNull(chromaFormat, "chromaFormat");
            return this;
        }

        /**
         * Sets the palette settings; see {@link TiffEncoderOptions#quantizeOptions()}.
         *
         * @param quantizeOptions the value
         * @return this builder
         */
        public Builder quantizeOptions(QuantizeOptions quantizeOptions) {
            this.quantizeOptions = Objects.requireNonNull(quantizeOptions, "quantizeOptions");
            return this;
        }

        /**
         * Sets the dithering of bilevel pages; see {@link TiffEncoderOptions#bilevelDithering()}.
         *
         * @param bilevelDithering the value
         * @return this builder
         */
        public Builder bilevelDithering(Dithering bilevelDithering) {
            this.bilevelDithering = Objects.requireNonNull(bilevelDithering, "bilevelDithering");
            return this;
        }

        /**
         * Writes strips of a fixed number of rows instead of tiles; see
         * {@link TiffEncoderOptions#rowsPerStrip()}.
         *
         * @param rowsPerStrip the value
         * @return this builder
         */
        public Builder strips(int rowsPerStrip) {
            this.rowsPerStrip = rowsPerStrip;
            this.stripsSet = true;
            this.tileWidth = 0;
            this.tileHeight = 0;
            this.tilesSet = false;
            return this;
        }

        /**
         * Writes strips whose row count the encoder chooses, about 64 KiB each, instead of tiles;
         * see {@link TiffEncoderOptions#rowsPerStrip()}.
         *
         * @return this builder
         */
        public Builder automaticStrips() {
            this.rowsPerStrip = 0;
            this.stripsSet = false;
            this.tileWidth = 0;
            this.tileHeight = 0;
            this.tilesSet = false;
            return this;
        }

        /**
         * Writes tiles instead of strips; see {@link TiffEncoderOptions#tileWidth()} and
         * {@link TiffEncoderOptions#tileHeight()}.
         *
         * @param tileWidth the tile width
         * @param tileHeight the tile height
         * @return this builder
         */
        public Builder tiles(int tileWidth, int tileHeight) {
            this.tileWidth = tileWidth;
            this.tileHeight = tileHeight;
            this.tilesSet = true;
            this.rowsPerStrip = 0;
            this.stripsSet = false;
            return this;
        }

        /**
         * Sets the byte order; see {@link TiffEncoderOptions#isBigEndian()}.
         *
         * @param bigEndian the value
         * @return this builder
         */
        public Builder bigEndian(boolean bigEndian) {
            this.bigEndian = bigEndian;
            return this;
        }

        /**
         * Chooses BigTIFF or classic TIFF; see {@link TiffEncoderOptions#isBigTiff()}.
         *
         * @param bigTiff the value
         * @return this builder
         */
        public Builder bigTiff(boolean bigTiff) {
            this.bigTiff = bigTiff;
            return this;
        }

        /**
         * Sets the pixel density of every page; see {@link TiffEncoderOptions#density()}.
         *
         * @param density the value
         * @return this builder
         */
        public Builder density(PixelDensity density) {
            this.density = Objects.requireNonNull(density, "density");
            return this;
        }

        /**
         * Takes the pixel density from the EXIF metadata, or writes 72 dots per inch; see
         * {@link TiffEncoderOptions#density()}.
         *
         * @return this builder
         */
        public Builder automaticDensity() {
            this.density = null;
            return this;
        }

        /**
         * Sets the display orientation of every page; see {@link TiffEncoderOptions#orientation()}.
         *
         * @param orientation the value
         * @return this builder
         */
        public Builder orientation(Orientation orientation) {
            this.orientation = Objects.requireNonNull(orientation, "orientation");
            return this;
        }

        /**
         * Takes the orientation from the EXIF metadata, or writes none; see
         * {@link TiffEncoderOptions#orientation()}.
         *
         * @return this builder
         */
        public Builder automaticOrientation() {
            this.orientation = null;
            return this;
        }

        /**
         * Sets the ICC profile embedded in every page; see {@link TiffEncoderOptions#colorProfile()}.
         *
         * @param colorProfile the value, or {@code null} for none
         * @return this builder
         */
        public Builder colorProfile(ColorProfile colorProfile) {
            this.colorProfile = colorProfile;
            return this;
        }

        /**
         * Sets the EXIF metadata of every page; see {@link TiffEncoderOptions#exif()}.
         *
         * @param exif the value
         * @return this builder
         */
        public Builder exif(ExifData exif) {
            this.exif = Objects.requireNonNull(exif, "exif");
            return this;
        }

        /**
         * Writes no EXIF metadata; see {@link TiffEncoderOptions#exif()}.
         *
         * @return this builder
         */
        public Builder noExif() {
            this.exif = null;
            return this;
        }

        /**
         * Sets the XMP packet of every page; see {@link TiffEncoderOptions#xmp()}.
         *
         * @param xmp the value
         * @return this builder
         */
        public Builder xmp(XmpPacket xmp) {
            this.xmp = Objects.requireNonNull(xmp, "xmp");
            return this;
        }

        /**
         * Writes no XMP packet; see {@link TiffEncoderOptions#xmp()}.
         *
         * @return this builder
         */
        public Builder noXmp() {
            this.xmp = null;
            return this;
        }

        /**
         * Sets the IPTC-IIM metadata of every page; see {@link TiffEncoderOptions#iptc()}.
         *
         * @param iptc the value
         * @return this builder
         */
        public Builder iptc(IptcData iptc) {
            this.iptc = Objects.requireNonNull(iptc, "iptc");
            return this;
        }

        /**
         * Writes no IPTC-IIM metadata; see {@link TiffEncoderOptions#iptc()}.
         *
         * @return this builder
         */
        public Builder noIptc() {
            this.iptc = null;
            return this;
        }

        /**
         * Sets the JPEG settings of each strip or tile; see {@link TiffEncoderOptions#jpegOptions()}.
         *
         * @param jpegOptions the value
         * @return this builder
         */
        public Builder jpegOptions(JpegEncoderOptions jpegOptions) {
            this.jpegOptions = Objects.requireNonNull(jpegOptions, "jpegOptions");
            return this;
        }

        /**
         * Sets the georeferencing of every page; see {@link TiffEncoderOptions#geoTiff()}.
         *
         * @param geoTiff the value
         * @return this builder
         */
        public Builder geoTiff(GeoTiff geoTiff) {
            this.geoTiff = Objects.requireNonNull(geoTiff, "geoTiff");
            return this;
        }

        /**
         * Writes no georeferencing; see {@link TiffEncoderOptions#geoTiff()}.
         *
         * @return this builder
         */
        public Builder noGeoTiff() {
            this.geoTiff = null;
            return this;
        }

        /**
         * Adds an extra entry to the directory of every page, replacing an extra entry of the same tag; see
         * {@link TiffEncoderOptions#tags()}.
         *
         * @param tag the entry
         * @return this builder
         * @throws IllegalArgumentException if the tag is one the encoder writes itself or another setting
         * writes
         */
        public Builder tag(TiffTag tag) {
            Objects.requireNonNull(tag, "tag");
            if (RESERVED_TAGS.contains(tag.number()) || GeoTiff.isGeoTiffTag(tag.number())) {
                throw new IllegalArgumentException("TIFF tag " + tag.number() + " is written by the encoder or by"
                        + " another setting, not as an extra entry");
            }
            tags.put(tag.number(), tag);
            return this;
        }

        /**
         * Removes the extra entry of a tag; see {@link TiffEncoderOptions#tags()}.
         *
         * @param number the tag number
         * @return this builder
         */
        public Builder removeTag(int number) {
            tags.remove(number);
            return this;
        }

        /**
         * Removes every extra entry; see {@link TiffEncoderOptions#tags()}.
         *
         * @return this builder
         */
        public Builder noTags() {
            tags.clear();
            return this;
        }

        /**
         * Sets the number of reduced-resolution levels of every page; see
         * {@link TiffEncoderOptions#overviews()}.
         *
         * @param overviews the number, 0 for none
         * @return this builder
         */
        public Builder overviews(int overviews) {
            this.overviews = overviews;
            return this;
        }

        /**
         * Writes the automatic number of reduced-resolution levels with every page; see
         * {@link TiffEncoderOptions#overviews()}.
         *
         * @return this builder
         */
        public Builder automaticOverviews() {
            this.overviews = -1;
            return this;
        }

        /**
         * Sets where reduced-resolution levels are written; see {@link TiffEncoderOptions#overviewPlacement()}.
         *
         * @param overviewPlacement the value
         * @return this builder
         */
        public Builder overviewPlacement(OverviewPlacement overviewPlacement) {
            this.overviewPlacement = Objects.requireNonNull(overviewPlacement, "overviewPlacement");
            return this;
        }

        /**
         * Sets the filter of reduced-resolution levels; see {@link TiffEncoderOptions#overviewFilter()}.
         *
         * @param overviewFilter the value
         * @return this builder
         */
        public Builder overviewFilter(ResizeFilter overviewFilter) {
            this.overviewFilter = Objects.requireNonNull(overviewFilter, "overviewFilter");
            return this;
        }

        /**
         * Chooses the Cloud Optimized GeoTIFF layout; see {@link TiffEncoderOptions#isCloudOptimized()}.
         *
         * @param cloudOptimized the value
         * @return this builder
         */
        public Builder cloudOptimized(boolean cloudOptimized) {
            this.cloudOptimized = cloudOptimized;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         * @throws IllegalArgumentException if the compression is not one
         * {@link TiffEncoderOptions#compression()} lists, the compression level is not in [1, 9], the rows
         * per strip are not positive or, for JPEG or subsampled Y'CbCr pages, not a multiple of the row
         * group {@link TiffEncoderOptions#rowsPerStrip()} describes, a tile dimension is not a positive
         * multiple of 16, the chroma format is {@code MONOCHROME} or {@code YUV440} (TIFF never
         * subsamples chroma more vertically than horizontally), the JPEG settings ask for
         * {@code YUV440} with JPEG compression, the layout is {@code PALETTE},
         * {@code BILEVEL} or {@code YCBCR} with a depth they do not take, the compression does not take the
         * layout, the depth or separate planes, as {@link TiffEncoderOptions#compression()} describes, or the
         * JPEG settings ask for more than {@link TiffEncoderOptions#jpegOptions()} takes
         */
        public TiffEncoderOptions build() {
            switch (compression) {
                case NONE, PACKBITS, LZW, DEFLATE, JPEG -> {
                }
                default -> throw new IllegalArgumentException("TIFF compression " + compression + " cannot be written");
            }
            Checks.inRange("compression level", compressionLevel, 1, 9);
            if (overviews < -1) {
                throw new IllegalArgumentException("the number of reduced-resolution levels " + overviews
                        + " is negative");
            }
            if (chromaFormat == ChromaFormat.MONOCHROME) {
                throw new IllegalArgumentException("a Y'CbCr page needs chroma; use the GRAY layout instead");
            }
            if (chromaFormat == ChromaFormat.YUV440
                    || compression == TiffCompression.JPEG && jpegOptions.chromaFormat() == ChromaFormat.YUV440) {
                throw new IllegalArgumentException("TIFF cannot subsample chroma vertically only (4:4:0)");
            }
            var fixedDepth = layout == Layout.PALETTE || layout == Layout.BILEVEL || layout == Layout.YCBCR;
            if (fixedDepth && depth != Depth.AUTO && !(layout == Layout.YCBCR && depth == Depth.EIGHT)) {
                throw new IllegalArgumentException("the " + layout + " layout has its own depth, not " + depth);
            }
            if (layout == Layout.LAB && depth != Depth.AUTO && depth != Depth.EIGHT && depth != Depth.SIXTEEN) {
                throw new IllegalArgumentException("L*a*b* pages have 8 or 16-bit samples, not " + depth);
            }
            var floatDepth = depth == Depth.FLOAT || depth == Depth.HALF_FLOAT || depth == Depth.DOUBLE;
            if (signedSamples && (fixedDepth || layout == Layout.LAB || floatDepth
                    || compression == TiffCompression.JPEG)) {
                throw new IllegalArgumentException("signed samples are integer gray, RGB or CMYK samples under a"
                        + " lossless byte-oriented compression, not " + layout + " " + depth + " " + compression);
            }
            var eightBit = depth == Depth.AUTO || depth == Depth.EIGHT;
            if (compression == TiffCompression.JPEG) {
                var jpeg = jpegOptions;
                var space = jpeg.colorSpace();
                var precision = jpeg.precision().orElse(8);
                var layoutFits = switch (space) {
                    case YCBCR -> layout == Layout.AUTO || layout == Layout.GRAY || layout == Layout.RGB
                            || layout == Layout.YCBCR;
                    case RGB -> layout == Layout.AUTO || layout == Layout.RGB;
                    case CMYK -> layout == Layout.CMYK;
                    case YCCK -> false;
                };
                var depthFits = precision == 8 ? eightBit : depth == Depth.AUTO || depth == Depth.SIXTEEN;
                if (!layoutFits || !depthFits || planar || (precision != 8 && precision != 12)) {
                    throw new IllegalArgumentException("JPEG-compressed TIFF pages hold interleaved 8 or 12-bit"
                            + " gray or Y'CbCr samples, RGB samples under the RGB color space or CMYK samples"
                            + " under the CMYK color space, not " + layout + " " + depth + " " + space + " at "
                            + precision + " bits");
                }
                if (jpeg.progressive() || jpeg.arithmetic() || jpeg.lossless() || jpeg.chromaQuality().isPresent()
                        || !jpeg.samplingFactors().isEmpty() || !jpeg.quantizationTables().isEmpty()
                        || !jpeg.quantizationSlots().isEmpty() || !jpeg.baselineQuantization()
                        || !jpeg.scanScript().isEmpty()) {
                    throw new IllegalArgumentException("JPEG-compressed TIFF pages take only the quality, chroma"
                            + " subsampling, color space, precision, Huffman optimization and restart interval of"
                            + " the JPEG settings");
                }
            }
            if (stripsSet) {
                Checks.positive("rows per strip", rowsPerStrip);
                var group = compression == TiffCompression.JPEG ? 8 * verticalSubsampling()
                        : layout == Layout.YCBCR ? verticalSubsampling() : 1;
                if (rowsPerStrip % group != 0) {
                    throw new IllegalArgumentException("rows per strip " + rowsPerStrip + " are not a multiple of "
                            + group);
                }
            }
            if (tilesSet) {
                Checks.positive("tile width", tileWidth);
                Checks.positive("tile height", tileHeight);
                if (tileWidth % 16 != 0 || tileHeight % 16 != 0) {
                    throw new IllegalArgumentException("tile size " + tileWidth + "x" + tileHeight
                            + " is not a multiple of 16");
                }
            }
            return new TiffEncoderOptions(this);
        }

        /**
         * {@return the vertical chroma subsampling of the color pages of these settings}
         */
        private int verticalSubsampling() {
            if (compression == TiffCompression.JPEG && (layout == Layout.GRAY
                    || jpegOptions.colorSpace() != JpegEncoderOptions.ColorSpace.YCBCR)) {
                return 1;
            }
            var format = compression == TiffCompression.JPEG ? jpegOptions.chromaFormat() : chromaFormat;
            return format == ChromaFormat.YUV420 ? 2 : 1;
        }
    }
}

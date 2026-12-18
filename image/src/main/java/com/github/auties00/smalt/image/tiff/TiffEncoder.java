package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Channel;
import com.github.auties00.smalt.image.Channel16Picture;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.ChannelType;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorModel;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.PixelDensity;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.internal.zlib.ZlibDeflater;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.image.jpeg.internal.JpegEncoding;
import com.github.auties00.smalt.image.jpeg.internal.JpegWriter;
import com.github.auties00.smalt.image.ops.Dithering;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.QuantizeOptions;
import com.github.auties00.smalt.image.tiff.internal.IfdBuilder;
import com.github.auties00.smalt.image.tiff.internal.LzwEncoder;
import com.github.auties00.smalt.image.tiff.internal.PackBits;
import com.github.auties00.smalt.image.tiff.internal.Predictor;
import com.github.auties00.smalt.image.tiff.internal.TiffExifWriter;
import com.github.auties00.smalt.image.tiff.internal.TiffTags;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.io.Output;
import com.github.auties00.smalt.internal.quantize.PictureQuantizer;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Encodes pictures as TIFF or BigTIFF files, one page per picture.
 *
 * <p>Each page is written with the samples {@link TiffEncoderOptions#layout()} and
 * {@link TiffEncoderOptions#depth()} select: gray, RGB or CMYK, with or without an unassociated
 * alpha sample, at 8, 16 or 32 bits, unsigned or signed ({@link TiffEncoderOptions#isSignedSamples()}), or
 * as 16, 32 or 64-bit floating point; palette indexes of 1 to 8 bits with a color map; bilevel pixels of one
 * bit; Y'CbCr, subsampled or not; or CIE L*a*b*. Samples are interleaved
 * ({@code PlanarConfiguration} 1) or, with {@link TiffEncoderOptions#isPlanar()}, in separate
 * planes, in strips or tiles, compressed with no compression, PackBits, LZW, Deflate or JPEG (TIFF Technical
 * Note 2; 8 or 12-bit gray, Y'CbCr, RGB or CMYK), as {@link TiffEncoderOptions#compression()} describes, and, for
 * LZW and Deflate, the horizontal or floating-point predictor. Every page records its pixel density (72 dots per inch
 * unless the options or the EXIF metadata give one), the orientation when one is given, and the
 * ICC profile, EXIF metadata, XMP packet, IPTC data, georeferencing ({@link GeoTiff}) and extra entries
 * ({@link TiffTag}) the options carry. Y'CbCr pictures are converted to RGB first, except under the
 * {@link TiffEncoderOptions.Layout#YCBCR} layout.
 *
 * <p>A page can carry reduced-resolution levels ({@link TiffEncoderOptions#overviews()}), in its
 * {@code SubIFDs} or in the main chain, and a file can be a Cloud Optimized GeoTIFF
 * ({@link TiffEncoderOptions#isCloudOptimized()}), whose layout the encoder's options decide; that file has
 * one page, written whole by {@link #addPage(Picture)}.
 *
 * <p>A {@link ChannelPicture} is written with its own channels under the
 * {@link TiffEncoderOptions.Layout#AUTO} layout, and under a layout naming exactly its channels
 * ({@link TiffEncoderOptions.Layout#CMYK} for a CMYK picture, for example): gray (black-is-zero),
 * RGB, CMYK (separated, {@code InkSet} 1) or named inks (separated, {@code InkSet} 2 with
 * {@code NumberOfInks} and, when
 * any ink is named, {@code InkNames}, each name up to its first NUL character), each extra channel
 * an extra sample (associated alpha, unassociated alpha, or unspecified). Its samples are written as
 * stored: 8 or 16-bit integers, or 32-bit IEEE floating point ({@code SampleFormat} 3) for a
 * {@link ChannelFloatPicture}; {@link TiffEncoderOptions.Depth#EIGHT},
 * {@link TiffEncoderOptions.Depth#SIXTEEN} and {@link TiffEncoderOptions.Depth#FLOAT} convert them
 * first, as {@link ImageOps#toChannel8(Picture)}, {@link ImageOps#toChannel16(Picture)} and
 * {@link ImageOps#toChannelFloat(Picture)} do. Under JPEG compression it is converted to
 * RGBA first; otherwise, with lossless settings, decoding such a page with
 * {@link com.github.auties00.smalt.image.ImageDecoderOptions#keepChannels()} (and
 * {@link com.github.auties00.smalt.image.ImageDecoderOptions#highBitDepth()} for 16-bit samples)
 * returns the same picture, sample for sample.
 *
 * <p>Pages are streamed: {@link #addPage(Picture)} compresses a page and its levels and writes them, keeping
 * only the directory of the last one in the main chain until the next page or {@link #finish()} fixes its
 * link, so a sink that cannot seek works and memory use does not grow with the page count. Strips and tiles
 * are compressed in parallel on the shared pool; the output does not depend on the thread count.
 *
 * <p>Interrupts: a call that ends with {@link InterruptedException} had no effect, and the same call or another one
 * can follow. {@link #addPage(Picture)} answers an interrupt while it compresses the page; once the page is
 * compressed, a write to the sink that an interrupt stops (which by the contract of {@link MediaSink} took nothing) and
 * the rest of the page are owed: the call returns with the interrupt status set, and the next call writes them first,
 * so the file is that of a run that was never interrupted. {@link #finish()} hands the last directory over in one
 * write and is taken back when that write is interrupted. A failed write leaves an incomplete file: every later
 * call then throws {@link IllegalStateException}.
 *
 * <p>An encoder is not thread-safe. The static methods are thread-safe.
 *
 * @implNote This implementation's LZW coder follows libtiff's code-width schedule (see
 * {@code LzwEncoder}); the Deflate streams are zlib streams from {@link ZlibDeflater}, as libtiff
 * writes them under compression 8. The pixels of a partial JPEG tile beyond the image repeat its last column and
 * row, which keeps lossy coding from ringing at the image edges.
 */
public final class TiffEncoder {
    /**
     * The target size of an automatic strip, in bytes.
     */
    private static final int STRIP_BYTES = 64 * 1024;

    /**
     * The 8x8 Bayer threshold matrix of ordered bilevel dithering, values 0 to 63.
     */
    private static final int[] BAYER = {
            0, 32, 8, 40, 2, 34, 10, 42, 48, 16, 56, 24, 50, 18, 58, 26,
            12, 44, 4, 36, 14, 46, 6, 38, 60, 28, 52, 20, 62, 30, 54, 22,
            3, 35, 11, 43, 1, 33, 9, 41, 51, 19, 59, 27, 49, 17, 57, 25,
            15, 47, 7, 39, 13, 45, 5, 37, 63, 31, 55, 23, 61, 29, 53, 21
    };

    /**
     * The sRGB primaries matrix of IEC 61966-2-1 from linear RGB to CIE XYZ, row-major, at the precision Bruce
     * Lindbloom publishes it.
     */
    private static final double[] SRGB_TO_XYZ = {
            0.4124564, 0.3575761, 0.1804375,
            0.2126729, 0.7151522, 0.0721750,
            0.0193339, 0.1191920, 0.9503041
    };

    /**
     * The X tristimulus value of the D65 white of {@link #SRGB_TO_XYZ}, Y being 1.
     */
    private static final double D65_X = 0.95047;

    /**
     * The Z tristimulus value of the D65 white of {@link #SRGB_TO_XYZ}, Y being 1.
     */
    private static final double D65_Z = 1.08883;

    /**
     * The largest side of the smallest automatic reduced-resolution level of a page in strips.
     */
    private static final int AUTOMATIC_OVERVIEW_SIDE = 256;

    /**
     * The size of the leader of each tile of a Cloud Optimized GeoTIFF: the tile size as a 4-byte
     * little-endian integer.
     */
    private static final int COG_LEADER = 4;

    /**
     * The size of the trailer of each tile of a Cloud Optimized GeoTIFF: its last 4 bytes, repeated.
     */
    private static final int COG_TRAILER = 4;

    /**
     * The ghost area of a Cloud Optimized GeoTIFF that follows the file header, as GDAL's COG driver writes
     * it: the size line counts the text after it, its last space included.
     */
    private static final byte[] COG_STRUCTURAL_METADATA = cogStructuralMetadata();

    /**
     * The options.
     */
    private final TiffEncoderOptions options;

    /**
     * The output, through which a call has its whole effect or none.
     */
    private final CallOutput output;

    /**
     * Whether values are little-endian.
     */
    private final boolean little;

    /**
     * Whether the file is a BigTIFF.
     */
    private final boolean big;

    /**
     * The number of bytes written, the offset of the next byte from the start of the file.
     */
    private long position;

    /**
     * The directory of the last page, waiting for its next pointer, or {@code null}.
     */
    private IfdBuilder pending;

    /**
     * The offset at which {@link #pending} is written.
     */
    private long pendingOffset;

    /**
     * The number of pages written.
     */
    private int pages;

    /**
     * Whether {@link #finish()} ran.
     */
    private boolean finished;

    /**
     * Whether a page, or the end of the file, began to reach the sink and did not end: the file is incomplete.
     */
    private boolean writing;

    /**
     * Opens an encoder writing to a sink with the {@link TiffEncoderOptions#defaults()}.
     *
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if {@code sink} is {@code null}
     */
    public TiffEncoder(MediaSink sink) {
        this(TiffEncoderOptions.defaults(), sink);
    }

    /**
     * Opens an encoder writing to a sink.
     *
     * <p>Offsets in the file are counted from the sink's position when the first page is added.
     * The byte order and the BigTIFF choice of {@code options} apply to the whole file.
     *
     * @param options the encoder settings
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if an argument is {@code null}
     */
    public TiffEncoder(TiffEncoderOptions options, MediaSink sink) {
        this.options = Objects.requireNonNull(options, "options");
        this.output = new CallOutput(sink);
        this.little = !options.isBigEndian();
        this.big = options.isBigTiff();
    }

    /**
     * Encodes a picture as a one-page TIFF with the {@link TiffEncoderOptions#defaults()}.
     *
     * @param picture the picture to encode
     * @return the complete file
     * @throws NullPointerException if {@code picture} is {@code null}
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        try {
            return encode(picture, TiffEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture as a one-page TIFF.
     *
     * @param picture the picture to encode
     * @param options the encoder settings
     * @return the complete file
     * @throws NullPointerException if an argument is {@code null}
     * @throws IllegalArgumentException if a strip is wider or taller than 65535 pixels under
     * {@link TiffCompression#JPEG}
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, TiffEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        return encode(List.of(Objects.requireNonNull(picture, "picture")), options);
    }

    /**
     * Encodes a picture as a one-page TIFF and writes it to a sink.
     *
     * @param picture the picture to encode
     * @param options the encoder settings
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if an argument is {@code null}
     * @throws IllegalArgumentException if a strip is wider or taller than 65535 pixels under
     * {@link TiffCompression#JPEG}
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, TiffEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(sink, "sink");
        // the file in one write, which an interrupt leaves untaken
        sink.write(encode(picture, options));
    }

    /**
     * Encodes pictures as a multi-page TIFF with the {@link TiffEncoderOptions#defaults()}.
     *
     * @param pictures the pictures, one page each, in order
     * @return the complete file
     * @throws NullPointerException if a picture is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(List<? extends Picture> pictures)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        try {
            return encode(pictures, TiffEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes pictures as a multi-page TIFF.
     *
     * @param pictures the pictures, one page each, in order
     * @param options the encoder settings
     * @return the complete file
     * @throws NullPointerException if an argument or a picture is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty, or a strip is wider or taller than 65535
     * pixels under {@link TiffCompression#JPEG}
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(List<? extends Picture> pictures, TiffEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        Objects.requireNonNull(pictures, "pictures");
        if (pictures.isEmpty()) {
            throw new IllegalArgumentException("a TIFF file needs at least one page");
        }
        var sink = MediaSink.memory();
        var out = Output.of(sink);
        var encoder = new TiffEncoder(options, sink);
        for (var picture : pictures) {
            encoder.place(encoder.encodePage(Objects.requireNonNull(picture, "picture"), encoder.options), out);
        }
        encoder.finish(out);
        return sink.toByteArray();
    }

    /**
     * Encodes pictures as a multi-page TIFF and writes it to a sink.
     *
     * @param pictures the pictures, one page each, in order
     * @param options the encoder settings
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if an argument or a picture is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty, or a strip is wider or taller than 65535
     * pixels under {@link TiffCompression#JPEG}
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(List<? extends Picture> pictures, TiffEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        Objects.requireNonNull(pictures, "pictures");
        if (pictures.isEmpty()) {
            throw new IllegalArgumentException("a TIFF file needs at least one page");
        }
        var encoder = new TiffEncoder(options, sink);
        for (var picture : pictures) {
            encoder.addPage(picture);
        }
        encoder.finish();
    }

    /**
     * Compresses a picture and writes it as the next page, with the encoder's options.
     *
     * @param picture the picture to add as the next page
     * @throws NullPointerException if {@code picture} is {@code null}
     * @throws IllegalArgumentException if a strip is wider or taller than 65535 pixels under
     * {@link TiffCompression#JPEG}, or an extra entry
     * ({@link TiffEncoderOptions#tags()}) has a BigTIFF type and the file is a classic TIFF
     * @throws IllegalStateException if {@link #finish()} already ran, or the file is cloud-optimized and has its
     * page
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted; the call had no effect
     */
    public void addPage(Picture picture)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        addPage(picture, options);
    }

    /**
     * Compresses a picture and writes it as the next page, with settings of its own.
     *
     * <p>Every setting of {@code pageOptions} applies to the page except the byte order, the
     * BigTIFF choice and the cloud-optimized layout, which are those of the encoder's options; so pages of one
     * file can differ in compression, layout, levels and metadata.
     *
     * @param picture the picture to add as the next page
     * @param pageOptions the settings of this page
     * @throws NullPointerException if an argument is {@code null}
     * @throws IllegalArgumentException if a strip is wider or taller than 65535 pixels under
     * {@link TiffCompression#JPEG}, or an extra entry
     * ({@link TiffEncoderOptions#tags()}) has a BigTIFF type and the file is a classic TIFF
     * @throws IllegalStateException if {@link #finish()} already ran, or the file is cloud-optimized and has its
     * page
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a classic file would exceed 4 GiB
     * @throws InterruptedException if the thread is interrupted; the call had no effect
     */
    public void addPage(Picture picture, TiffEncoderOptions pageOptions)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        var page = encodePage(picture, pageOptions);
        // the page's bytes are written once it is compressed; a write an interrupt stops is owed to the next call
        output.begin();
        try {
            place(page, Output.of(output));
        } finally {
            output.end();
        }
    }

    /**
     * Checks and compresses the next page, without writing it: an interrupt leaves the encoder as it was.
     *
     * @param picture the picture to encode
     * @param pageOptions the settings of this page
     * @return the page, for {@link #place}
     * @throws MediaException.Unsupported if the encoder cannot store the picture
     * @throws MediaException.CapacityExceeded if the picture does not fit the fields of the format
     * @throws InterruptedException if the call was interrupted
     */
    private Page encodePage(Picture picture, TiffEncoderOptions pageOptions)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(pageOptions, "pageOptions");
        if (finished) {
            throw new IllegalStateException("the TIFF file is finished");
        }
        checkWritten();
        var cloudOptimized = options.isCloudOptimized();
        if (cloudOptimized && pages > 0) {
            throw new IllegalStateException("a Cloud Optimized GeoTIFF has one page");
        }
        if (cloudOptimized && !pageOptions.isCloudOptimized()) {
            pageOptions = pageOptions.toBuilder().cloudOptimized(true).build();
        }
        checkTags(pageOptions);
        try (var _ = ParallelBands.operation()) {
            return new Page(encodeLevels(picture, pageOptions), pageOptions);
        }
    }

    /**
     * Writes a compressed page as the next one.
     *
     * @param page the compressed page
     * @param out the output of the file
     * @throws X if writing the output fails
     * @throws MediaException.CapacityExceeded if the page does not fit the offsets of the file
     * @throws Y if the wait for the output is interrupted
     */
    private <X extends Exception, Y extends Exception> void place(Page page, Output<X, Y> out)
            throws X, MediaException.CapacityExceeded, Y {
        if (options.isCloudOptimized()) {
            writeCloudOptimized(page.levels(), page.options(), out);
        } else {
            writeLevels(page.levels(), page.options(), out);
        }
        pages++;
        writing = false;
    }

    /**
     * A page compressed and not yet written.
     *
     * @param levels the page and its reduced-resolution levels
     * @param options the settings of the page
     */
    private record Page(List<Encoded> levels, TiffEncoderOptions options) {
    }

    /**
     * Writes the last page's directory, completing the file.
     *
     * @throws IllegalStateException if no page was added or the file is already finished
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted; the call had no effect
     */
    public void finish() throws IOException, InterruptedException {
        var pending = this.pending;
        var pendingOffset = this.pendingOffset;
        var position = this.position;
        var writing = this.writing;
        var finished = this.finished;
        // the last directory is gathered and handed over at the end; an interrupt takes the call back
        output.<RuntimeException, RuntimeException, RuntimeException>finish(() -> finish(Output.of(output)), () -> {
            this.pending = pending;
            this.pendingOffset = pendingOffset;
            this.position = position;
            this.writing = writing;
            this.finished = finished;
        });
    }

    /**
     * Writes the last page's directory to an output, completing the file.
     *
     * @param out the output of the file
     */
    private <X extends Exception, Y extends Exception> void finish(Output<X, Y> out) throws X, Y {
        if (finished) {
            throw new IllegalStateException("the TIFF file is already finished");
        }
        checkWritten();
        if (pages == 0) {
            throw new IllegalStateException("a TIFF file needs at least one page");
        }
        if (pending != null) {
            write(out, pending.write(pendingOffset, 0));
            pending = null;
        }
        writing = false;
        finished = true;
    }

    /**
     * Holds one compressed directory's worth of data: a page or one of its reduced-resolution levels.
     *
     * @param samples the samples the directory describes
     * @param chunks the compressed strips or tiles
     * @param level whether it is a reduced-resolution level
     */
    private record Encoded(Samples samples, Chunks chunks, boolean level) {
        /**
         * {@return the total size of the compressed strips or tiles}
         */
        long total() {
            var total = 0L;
            for (var chunk : chunks.data()) {
                total += chunk.length;
            }
            return total;
        }
    }

    /**
     * Requires the extra entries of a page's settings to fit the file.
     *
     * @param pageOptions the settings of the page
     * @throws IllegalArgumentException if an entry has a BigTIFF type and the file is a classic TIFF
     */
    private void checkTags(TiffEncoderOptions pageOptions) {
        if (big) {
            return;
        }
        for (var tag : pageOptions.tags()) {
            if (tag.type().isBigTiff()) {
                throw new IllegalArgumentException("TIFF tag " + tag.number() + " has the BigTIFF type " + tag.type()
                        + ", which a classic TIFF file cannot hold");
            }
        }
    }

    /**
     * Converts and compresses a page and its reduced-resolution levels.
     *
     * @param picture the page
     * @param pageOptions the settings of the page
     * @return the page, then its levels from the largest to the smallest
     * @throws MediaException.Unsupported if the encoder cannot store the picture
     * @throws MediaException.CapacityExceeded if the picture does not fit the fields of the format
     * @throws InterruptedException if the call was interrupted
     */
    private List<Encoded> encodeLevels(Picture picture, TiffEncoderOptions pageOptions)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var levels = new ArrayList<Encoded>();
        var page = Samples.of(picture, pageOptions, little);
        levels.add(new Encoded(page, compress(page, pageOptions), false));
        var count = levelCount(picture.width(), picture.height(), pageOptions);
        var level = picture;
        for (var i = 0; i < count && (level.width() > 1 || level.height() > 1); i++) {
            level = halved(level, pageOptions);
            var samples = Samples.of(level, pageOptions, little);
            levels.add(new Encoded(samples, compress(samples, pageOptions), true));
        }
        return levels;
    }

    /**
     * Returns the next reduced-resolution level of a page: the picture halved, rounding up.
     *
     * @param level the larger level
     * @param pageOptions the settings of the page
     * @return the smaller level
     */
    private static Picture halved(Picture level, TiffEncoderOptions pageOptions) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        try {
            return ImageOps.resize(level, (level.width() + 1) / 2, (level.height() + 1) / 2,
                    pageOptions.overviewFilter());
        } catch (MediaException.LimitExceeded exception) {
            throw new AssertionError("a smaller picture is not bounded by the limits", exception);
        }
    }

    /**
     * Returns the number of reduced-resolution levels a page gets.
     *
     * @param width the page width
     * @param height the page height
     * @param pageOptions the settings of the page
     * @return the number of levels asked for, or the automatic number
     */
    private static int levelCount(int width, int height, TiffEncoderOptions pageOptions) {
        var asked = pageOptions.overviews();
        if (asked.isPresent()) {
            return asked.getAsInt();
        }
        var maxWidth = pageOptions.tileWidth().orElse(AUTOMATIC_OVERVIEW_SIDE);
        var maxHeight = pageOptions.tileHeight().orElse(AUTOMATIC_OVERVIEW_SIDE);
        var count = 0;
        long w = width;
        long h = height;
        while (w > maxWidth || h > maxHeight) {
            w = (w + 1) / 2;
            h = (h + 1) / 2;
            count++;
        }
        return count;
    }

    /**
     * Writes a page and its reduced-resolution levels after the data written so far: the strips or tiles of
     * all of them, then the directories of the levels and the page in the order of their placement, the
     * last directory of the main chain staying pending until the next page fixes its link.
     *
     * @param levels the page, then its levels
     * @param pageOptions the settings of the page
     */
    private <X extends Exception, Y extends Exception> void writeLevels(List<Encoded> levels,
                                                                       TiffEncoderOptions pageOptions,
                                                                       Output<X, Y> out)
            throws X, MediaException.CapacityExceeded, Y {
        var count = levels.size();
        var at = pending == null ? (big ? 16L : 8L) : pendingOffset + pending.size();
        var offsets = new long[count][];
        var counts = new long[count][];
        for (var i = 0; i < count; i++) {
            var data = levels.get(i).chunks().data();
            offsets[i] = new long[data.length];
            counts[i] = new long[data.length];
            for (var j = 0; j < data.length; j++) {
                offsets[i][j] = at;
                counts[i][j] = data[j].length;
                at += data[j].length;
            }
        }
        var directories = new IfdBuilder[count];
        for (var i = 0; i < count; i++) {
            directories[i] = directory(levels.get(i), offsets[i], counts[i], pageOptions);
        }
        var mainChain = pageOptions.overviewPlacement() == TiffEncoderOptions.OverviewPlacement.MAIN_CHAIN;
        // the directory left pending comes last: the deepest level of a main chain, or the page itself
        var order = new int[count];
        for (var i = 0; i < count; i++) {
            order[i] = mainChain ? i : (i + 1) % count;
        }
        var directoryOffsets = new long[count];
        var position = (at + 1) & ~1L;
        for (var i = 0; i < count; i++) {
            directoryOffsets[order[i]] = position;
            if (!mainChain && order[i] == 0 && count > 1) {
                directories[0].offsets(TiffTags.SUB_IFDS, Arrays.copyOfRange(directoryOffsets, 1, count));
            }
            position += directories[order[i]].size();
        }
        checkOffset(position);
        if (pending == null) {
            writeHeader(out, directoryOffsets[0]);
        } else {
            write(out, pending.write(pendingOffset, directoryOffsets[0]));
        }
        for (var level : levels) {
            for (var chunk : level.chunks().data()) {
                write(out, chunk);
            }
        }
        if ((this.position & 1) != 0) {
            write(out, new byte[1]);
        }
        for (var i = 0; i < count - 1; i++) {
            var index = order[i];
            var next = mainChain ? directoryOffsets[order[i + 1]] : 0;
            write(out, directories[index].write(directoryOffsets[index], next));
        }
        var last = order[count - 1];
        pending = directories[last];
        pendingOffset = directoryOffsets[last];
    }

    /**
     * Writes a page and its reduced-resolution levels as a complete Cloud Optimized GeoTIFF, as
     * {@link TiffEncoderOptions#isCloudOptimized()} describes.
     *
     * @param levels the page, then its levels
     * @param pageOptions the settings of the page
     */
    private <X extends Exception, Y extends Exception> void writeCloudOptimized(List<Encoded> levels,
                                                                               TiffEncoderOptions pageOptions,
                                                                               Output<X, Y> out)
            throws X, MediaException.CapacityExceeded, Y {
        var count = levels.size();
        var header = big ? 16 : 8;
        var start = (header + COG_STRUCTURAL_METADATA.length + 1) & ~1L;
        var offsets = new long[count][];
        var counts = new long[count][];
        for (var i = 0; i < count; i++) {
            var data = levels.get(i).chunks().data();
            offsets[i] = new long[data.length];
            counts[i] = new long[data.length];
            for (var j = 0; j < data.length; j++) {
                counts[i][j] = data[j].length;
            }
        }
        // the sizes of the directories do not depend on the offsets they hold
        var directoryOffsets = new long[count];
        var position = start;
        for (var i = 0; i < count; i++) {
            directoryOffsets[i] = position;
            position += directory(levels.get(i), offsets[i], counts[i], pageOptions).size();
        }
        for (var i = count - 1; i >= 0; i--) {
            for (var j = 0; j < counts[i].length; j++) {
                offsets[i][j] = position + COG_LEADER;
                position += COG_LEADER + counts[i][j] + COG_TRAILER;
            }
        }
        checkOffset(position);
        writeHeader(out, directoryOffsets[0]);
        write(out, COG_STRUCTURAL_METADATA);
        if ((this.position & 1) != 0) {
            write(out, new byte[1]);
        }
        for (var i = 0; i < count; i++) {
            var next = i + 1 < count ? directoryOffsets[i + 1] : 0;
            write(out, directory(levels.get(i), offsets[i], counts[i], pageOptions).write(directoryOffsets[i], next));
        }
        for (var i = count - 1; i >= 0; i--) {
            for (var chunk : levels.get(i).chunks().data()) {
                var block = new byte[COG_LEADER + chunk.length + COG_TRAILER];
                var size = chunk.length;
                block[0] = (byte) size;
                block[1] = (byte) (size >>> 8);
                block[2] = (byte) (size >>> 16);
                block[3] = (byte) (size >>> 24);
                System.arraycopy(chunk, 0, block, COG_LEADER, size);
                // the trailer repeats the last 4 bytes of the block, which reach into the leader for a tiny tile
                System.arraycopy(block, COG_LEADER + size - COG_TRAILER, block, COG_LEADER + size, COG_TRAILER);
                write(out, block);
            }
        }
    }

    /**
     * Returns the number of pages written so far.
     *
     * @return the page count
     */
    public int pageCount() {
        return pages;
    }

    /**
     * Holds the stored samples of one plane: rows of units, a unit being a pixel of interleaved
     * samples, one sample of a separate plane, or a Y'CbCr data unit.
     *
     * @param data the rows, {@link #rowBytes()} bytes each
     * @param unitsWide the units per row
     * @param unitRows the number of rows of units
     * @param unitBits the bits of one unit
     * @param subsampleX the pixels across one unit
     * @param subsampleY the pixel rows of one unit
     */
    private record Plane(byte[] data, int unitsWide, int unitRows, int unitBits, int subsampleX, int subsampleY) {
        /**
         * {@return the size of one row of units, padded to a byte}
         */
        int rowBytes() {
            return (int) (((long) unitsWide * unitBits + 7) / 8);
        }
    }

    /**
     * Holds the samples of one page, ready to be cut into strips or tiles.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param channels the samples per pixel
     * @param bits the bits per sample: 1, 2, 4, 8, 16 or 32
     * @param floating whether the samples are IEEE floating point
     * @param photometric the {@code PhotometricInterpretation} code
     * @param extras the {@code ExtraSamples} codes, one per extra sample
     * @param inks the number of inks of an ink set other than CMYK, or 0
     * @param inkNames the {@code InkNames} text, or {@code null}
     * @param colorMap the {@code ColorMap} values, or {@code null}
     * @param ycbcr the Y'CbCr description, or {@code null}
     * @param jpeg the chroma layout of the JPEG streams, or {@code null} for another compression
     * @param planes the planes: one of interleaved samples, or one per sample
     * @param signed whether integer samples are signed ({@code SampleFormat} 2)
     * @param codedBits the {@code BitsPerSample} written: {@link #bits()}, except for 12-bit JPEG streams coded
     * from 16-bit samples
     */
    private record Samples(int width, int height, int channels, int bits, boolean floating, int photometric,
                           int[] extras, int inks, String inkNames, int[] colorMap, YCbCr ycbcr, ChromaFormat jpeg,
                           Plane[] planes, boolean signed, int codedBits) {
        /**
         * Describes unsigned or floating-point samples written at their own depth.
         *
         * @param width the width in pixels
         * @param height the height in pixels
         * @param channels the samples per pixel
         * @param bits the bits per sample
         * @param floating whether the samples are IEEE floating point
         * @param photometric the {@code PhotometricInterpretation} code
         * @param extras the {@code ExtraSamples} codes
         * @param inks the number of inks of an ink set other than CMYK, or 0
         * @param inkNames the {@code InkNames} text, or {@code null}
         * @param colorMap the {@code ColorMap} values, or {@code null}
         * @param ycbcr the Y'CbCr description, or {@code null}
         * @param jpeg the chroma layout of the JPEG streams, or {@code null}
         * @param planes the sample planes, one for an interleaved layout
         */
        Samples(int width, int height, int channels, int bits, boolean floating, int photometric, int[] extras,
                int inks, String inkNames, int[] colorMap, YCbCr ycbcr, ChromaFormat jpeg, Plane[] planes) {
            this(width, height, channels, bits, floating, photometric, extras, inks, inkNames, colorMap, ycbcr, jpeg,
                    planes, false, bits);
        }

        /**
         * {@return whether the strips or tiles are JPEG streams that the abbreviated 8-bit gray or Y'CbCr path
         * of {@code JpegWriter} cannot code: 12-bit, RGB or CMYK streams}
         */
        boolean completeJpegStreams() {
            return jpeg != null && (codedBits != 8 || photometric == 2 || photometric == 5);
        }
        /**
         * Converts a picture to the samples the options select.
         *
         * @param picture the picture to convert
         * @param options the encoder settings
         * @param little whether multi-byte samples are little-endian
         * @return the samples
         */
        static Samples of(Picture picture, TiffEncoderOptions options, boolean little)
                throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
            var compression = options.compression();
            var layout = options.layout();
            var planar = options.isPlanar();
            if (compression == TiffCompression.JPEG) {
                var jpeg = options.jpegOptions();
                return jpeg.precision().orElse(8) == 8 && jpeg.colorSpace() == JpegEncoderOptions.ColorSpace.YCBCR
                        ? jpeg(picture, options) : generalJpeg(picture, options, little);
            }
            if (layout == TiffEncoderOptions.Layout.BILEVEL) {
                return bilevel(picture, options.bilevelDithering());
            }
            if (layout == TiffEncoderOptions.Layout.PALETTE) {
                return palette(picture, options.quantizeOptions());
            }
            if (layout == TiffEncoderOptions.Layout.YCBCR) {
                return ycbcr(picture, options.chromaFormat(), planar);
            }
            var depth = options.depth();
            if (layout == TiffEncoderOptions.Layout.LAB) {
                var wide = depth == TiffEncoderOptions.Depth.SIXTEEN
                        || (depth == TiffEncoderOptions.Depth.AUTO && picture.bitDepth() > 8);
                return lab(picture, wide, little, planar);
            }
            ChannelPicture source;
            if (picture instanceof ChannelPicture channels && (layout == TiffEncoderOptions.Layout.AUTO
                    || channels.layout().equals(target(layout, true, true)))) {
                source = channels;
            } else {
                var wide = switch (depth) {
                    case AUTO -> picture.bitDepth() > 8;
                    case EIGHT -> false;
                    case SIXTEEN, FLOAT, THIRTY_TWO, HALF_FLOAT, DOUBLE -> true;
                };
                source = wide ? packed16(picture instanceof Rgba16Picture rgba ? rgba : ImageOps.toRgba16(picture), layout)
                        : packed(ImageOps.toRgba(picture), layout);
                if (depth == TiffEncoderOptions.Depth.AUTO && picture instanceof ChannelFloatPicture) {
                    depth = TiffEncoderOptions.Depth.FLOAT;
                }
            }
            var converted = switch (depth) {
                case AUTO -> source;
                case EIGHT -> ImageOps.toChannel8(source);
                case SIXTEEN, THIRTY_TWO -> ImageOps.toChannel16(source);
                case FLOAT, HALF_FLOAT, DOUBLE -> ImageOps.toChannelFloat(source);
            };
            var bits = switch (depth) {
                case THIRTY_TWO -> 32;
                case HALF_FLOAT -> 16;
                case DOUBLE -> 64;
                default -> converted.bitDepth();
            };
            return channels(converted, little, planar, bits, options.isSignedSamples());
        }

        /**
         * Builds the 8-bit channel picture of a packed layout.
         *
         * @param picture the pixels
         * @param layout the requested layout
         * @return the channel picture
     * @throws InterruptedException if the thread is interrupted
         */
        private static Channel8Picture packed(RgbaPicture picture, TiffEncoderOptions.Layout layout)
            throws InterruptedException {
            var width = picture.width();
            var height = picture.height();
            var pixels = picture.pixels();
            var stride = picture.stride();
            var gray = true;
            var translucent = false;
            if (layout == TiffEncoderOptions.Layout.AUTO) {
                for (var y = 0; y < height && (gray || !translucent); y++) {
                    for (var x = 0; x < width; x++) {
                        var at = y * stride + x * 4;
                        gray &= pixels[at] == pixels[at + 1] && pixels[at] == pixels[at + 2];
                        translucent |= picture.hasAlpha() && pixels[at + 3] != (byte) 0xFF;
                    }
                }
            }
            var target = target(layout, !gray, translucent);
            var count = target.count();
            var out = new byte[Math.multiplyExact(Math.multiplyExact(width, height), count)];
            var cmyk = target.colorModel() == ColorModel.CMYK;
            var colors = target.colorChannels();
            var alpha = count > colors;
            var o = 0;
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                for (var x = 0; x < width; x++) {
                    var at = y * stride + x * 4;
                    var r = pixels[at] & 0xFF;
                    var g = pixels[at + 1] & 0xFF;
                    var b = pixels[at + 2] & 0xFF;
                    if (cmyk) {
                        var k = 255 - Math.max(r, Math.max(g, b));
                        out[o] = (byte) ink(r, k, 255);
                        out[o + 1] = (byte) ink(g, k, 255);
                        out[o + 2] = (byte) ink(b, k, 255);
                        out[o + 3] = (byte) k;
                    } else if (colors == 3) {
                        out[o] = (byte) r;
                        out[o + 1] = (byte) g;
                        out[o + 2] = (byte) b;
                    } else {
                        out[o] = (byte) luma(r, g, b);
                    }
                    if (alpha) {
                        out[o + colors] = pixels[at + 3];
                    }
                    o += count;
                }
            }
            return Channel8Picture.of(width, height, width * count, out, target);
        }

        /**
         * Builds the 16-bit channel picture of a packed layout.
         *
         * @param picture the pixels
         * @param layout the requested layout
         * @return the channel picture
     * @throws InterruptedException if the thread is interrupted
         */
        private static Channel16Picture packed16(Rgba16Picture picture, TiffEncoderOptions.Layout layout)
            throws InterruptedException {
            var width = picture.width();
            var height = picture.height();
            var pixels = picture.pixels();
            var stride = picture.stride();
            var gray = true;
            var translucent = false;
            if (layout == TiffEncoderOptions.Layout.AUTO) {
                for (var y = 0; y < height && (gray || !translucent); y++) {
                    for (var x = 0; x < width; x++) {
                        var at = y * stride + x * 4;
                        gray &= pixels[at] == pixels[at + 1] && pixels[at] == pixels[at + 2];
                        translucent |= picture.hasAlpha() && pixels[at + 3] != (short) 0xFFFF;
                    }
                }
            }
            var target = target(layout, !gray, translucent);
            var count = target.count();
            var out = new short[Math.multiplyExact(Math.multiplyExact(width, height), count)];
            var cmyk = target.colorModel() == ColorModel.CMYK;
            var colors = target.colorChannels();
            var alpha = count > colors;
            var o = 0;
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                for (var x = 0; x < width; x++) {
                    var at = y * stride + x * 4;
                    var r = pixels[at] & 0xFFFF;
                    var g = pixels[at + 1] & 0xFFFF;
                    var b = pixels[at + 2] & 0xFFFF;
                    if (cmyk) {
                        var k = 65535 - Math.max(r, Math.max(g, b));
                        out[o] = (short) ink(r, k, 65535);
                        out[o + 1] = (short) ink(g, k, 65535);
                        out[o + 2] = (short) ink(b, k, 65535);
                        out[o + 3] = (short) k;
                    } else if (colors == 3) {
                        out[o] = (short) r;
                        out[o + 1] = (short) g;
                        out[o + 2] = (short) b;
                    } else {
                        out[o] = (short) luma(r, g, b);
                    }
                    if (alpha) {
                        out[o + colors] = pixels[at + 3];
                    }
                    o += count;
                }
            }
            return Channel16Picture.of(width, height, width * count, out, target);
        }

        /**
         * Resolves the channels of a packed layout.
         *
         * @param layout the requested layout
         * @param color whether the {@code AUTO} layout writes color
         * @param translucent whether the {@code AUTO} layout writes alpha
         * @return the channels
         */
        private static PixelLayout target(TiffEncoderOptions.Layout layout, boolean color, boolean translucent) {
            return switch (layout) {
                case GRAY -> PixelLayout.GRAY;
                case GRAY_ALPHA -> PixelLayout.GRAY_ALPHA;
                case RGB -> PixelLayout.RGB;
                case RGBA -> PixelLayout.RGBA;
                case CMYK -> PixelLayout.CMYK;
                case CMYK_ALPHA -> PixelLayout.CMYKA;
                default -> color ? (translucent ? PixelLayout.RGBA : PixelLayout.RGB)
                        : (translucent ? PixelLayout.GRAY_ALPHA : PixelLayout.GRAY);
            };
        }

        /**
         * Returns the ink amount that turns back into a color component exactly.
         *
         * <p>The inverse conversion is {@code round((max - ink) * (max - black) / max)}; its steps
         * are at most 1 since {@code max - black} is at least the component, so the smallest ink
         * giving the component exists and is found from the estimate by stepping.
         *
         * @param component the red, green or blue value, at most {@code max - black}
         * @param black the black amount
         * @param max the largest sample value, 255 or 65535
         * @return the ink amount
         */
        private static int ink(int component, int black, int max) {
            var white = max - black;
            if (white == 0) {
                return 0;
            }
            var ink = (int) Math.clamp(max - ((long) component * max + white / 2) / white, 0, max);
            while (ink > 0 && back(ink - 1, black, max) <= component) {
                ink--;
            }
            while (ink < max && back(ink, black, max) > component) {
                ink++;
            }
            while (ink > 0 && back(ink - 1, black, max) == component) {
                ink--;
            }
            return ink;
        }

        /**
         * {@return the color component an ink and black amount convert to}
         *
         * @param ink the ink amount
         * @param black the black amount
         * @param max the largest sample value
         */
        private static int back(int ink, int black, int max) {
            return (int) (((long) (max - ink) * (max - black) + max / 2) / max);
        }

        /**
         * Builds bilevel samples, one bit per pixel with 1 for black.
         *
         * @param picture the pixels
         * @param dithering how luma becomes black or white
         * @return the samples
         */
        private static Samples bilevel(Picture picture, Dithering dithering) throws MediaException.Unsupported,
                MediaException.CapacityExceeded, InterruptedException {
            var rgba = ImageOps.toRgba(picture);
            var width = rgba.width();
            var height = rgba.height();
            var pixels = rgba.pixels();
            var stride = rgba.stride();
            var rowBytes = (width + 7) >>> 3;
            var data = new byte[Math.multiplyExact(rowBytes, height)];
            var luma = new int[width];
            var error = dithering == Dithering.FLOYD_STEINBERG || dithering == Dithering.SIERRA
                    ? new int[2][width + 4] : null;
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                for (var x = 0; x < width; x++) {
                    var at = y * stride + x * 4;
                    luma[x] = luma(pixels[at] & 0xFF, pixels[at + 1] & 0xFF, pixels[at + 2] & 0xFF);
                }
                var row = y * rowBytes;
                switch (dithering) {
                    case NONE -> {
                        for (var x = 0; x < width; x++) {
                            if (luma[x] < 128) {
                                data[row + (x >>> 3)] |= (byte) (0x80 >>> (x & 7));
                            }
                        }
                    }
                    case ORDERED -> {
                        for (var x = 0; x < width; x++) {
                            if (luma[x] < BAYER[(y & 7) * 8 + (x & 7)] * 4 + 2) {
                                data[row + (x >>> 3)] |= (byte) (0x80 >>> (x & 7));
                            }
                        }
                    }
                    default -> diffuse(luma, error, y, width, dithering == Dithering.SIERRA, data, row);
                }
            }
            var plane = new Plane(data, width, height, 1, 1, 1);
            return new Samples(width, height, 1, 1, false, 0, new int[0], 0, null, null, null, null,
                    new Plane[]{plane});
        }

        /**
         * Thresholds one row with error diffusion in serpentine order: even rows left to right, odd
         * rows right to left.
         *
         * @param luma the luma of the row
         * @param error the error carried into this row (index 0) and the next (index 1), offset by 2
         * pixels; rotated by this method
         * @param y the row index
         * @param width the pixels per row
         * @param sierra whether the two-row Sierra weights apply rather than Floyd-Steinberg's
         * @param data the bits, updated
         * @param row the index of the row's first byte
         */
        private static void diffuse(int[] luma, int[][] error, int y, int width, boolean sierra, byte[] data,
                                    int row) {
            var current = error[0];
            var next = error[1];
            Arrays.fill(next, 0);
            var forward = (y & 1) == 0;
            for (var i = 0; i < width; i++) {
                var x = forward ? i : width - 1 - i;
                var direction = forward ? 1 : -1;
                var value = luma[x] + current[x + 2] / 16;
                var black = value < 128;
                if (black) {
                    data[row + (x >>> 3)] |= (byte) (0x80 >>> (x & 7));
                }
                var e = value - (black ? 0 : 255);
                if (sierra) {
                    current[x + 2 + direction] += e * 4;
                    current[x + 2 + 2 * direction] += e * 3;
                    next[x + 2 - 2 * direction] += e;
                    next[x + 2 - direction] += e * 2;
                    next[x + 2] += e * 3;
                    next[x + 2 + direction] += e * 2;
                    next[x + 2 + 2 * direction] += e;
                } else {
                    current[x + 2 + direction] += e * 7;
                    next[x + 2 - direction] += e * 3;
                    next[x + 2] += e * 5;
                    next[x + 2 + direction] += e;
                }
            }
            error[0] = next;
            error[1] = current;
        }

        /**
         * Builds palette samples and their color map.
         *
         * @param picture the pixels
         * @param settings the palette settings
         * @return the samples
         */
        private static Samples palette(Picture picture, QuantizeOptions settings) throws MediaException.Unsupported,
                MediaException.CapacityExceeded, InterruptedException {
            var rgba = ImageOps.toRgba(picture);
            var width = rgba.width();
            var height = rgba.height();
            var opaque = RgbaPicture.allocate(width, height, false);
            var source = rgba.pixels();
            var target = opaque.pixels();
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                System.arraycopy(source, y * rgba.stride(), target, y * opaque.stride(), width * 4);
                for (var x = 0; x < width; x++) {
                    target[y * opaque.stride() + x * 4 + 3] = (byte) 0xFF;
                }
            }
            var quantized = PictureQuantizer.quantize(opaque, settings);
            var palette = quantized.palette();
            var bits = palette.length <= 2 ? 1 : palette.length <= 4 ? 2 : palette.length <= 16 ? 4 : 8;
            var indices = quantized.indices();
            var rowBytes = (width * bits + 7) >>> 3;
            var data = new byte[Math.multiplyExact(rowBytes, height)];
            var perByte = 8 / bits;
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                for (var x = 0; x < width; x++) {
                    var index = indices[y * width + x] & 0xFF;
                    var shift = 8 - bits - (x % perByte) * bits;
                    data[y * rowBytes + x / perByte] |= (byte) (index << shift);
                }
            }
            var entries = 1 << bits;
            var colorMap = new int[3 * entries];
            for (var i = 0; i < palette.length; i++) {
                colorMap[i] = (palette[i] >>> 16 & 0xFF) * 257;
                colorMap[entries + i] = (palette[i] >>> 8 & 0xFF) * 257;
                colorMap[2 * entries + i] = (palette[i] & 0xFF) * 257;
            }
            var plane = new Plane(data, width, height, bits, 1, 1);
            return new Samples(width, height, 1, bits, false, 3, new int[0], 0, null, colorMap, null, null,
                    new Plane[]{plane});
        }

        /**
         * Builds Y'CbCr samples.
         *
         * @param picture the pixels
         * @param format the chroma layout
         * @param planar whether the planes are written separately
         * @return the samples
         */
        private static Samples ycbcr(Picture picture, ChromaFormat format, boolean planar)
                throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
            var color = ColorInfo.JPEG;
            if (picture instanceof YuvPicture source && source.color().matrix().effective().kr().isPresent()) {
                color = source.color().withMatrix(source.color().matrix().effective());
            }
            var yuv = ImageOps.toYuv(picture, format, color);
            var width = yuv.width();
            var height = yuv.height();
            var sx = format == ChromaFormat.YUV444 ? 1 : 2;
            var sy = format == ChromaFormat.YUV420 ? 2 : 1;
            var chromaWidth = (width + sx - 1) / sx;
            var chromaHeight = (height + sy - 1) / sy;
            var luma = yuv.y();
            var cb = yuv.u();
            var cr = yuv.v();
            var lumaStride = yuv.yStride();
            var chromaStride = yuv.uvStride();
            Plane[] planes;
            if (planar) {
                planes = new Plane[]{
                        new Plane(tight(luma, lumaStride, width, height), width, height, 8, 1, 1),
                        new Plane(tight(cb, chromaStride, chromaWidth, chromaHeight), chromaWidth, chromaHeight, 8, sx, sy),
                        new Plane(tight(cr, chromaStride, chromaWidth, chromaHeight), chromaWidth, chromaHeight, 8, sx, sy)
                };
            } else {
                var unit = sx * sy + 2;
                var data = new byte[Math.multiplyExact(Math.multiplyExact(chromaWidth, chromaHeight), unit)];
                var o = 0;
                for (var cy = 0; cy < chromaHeight; cy++) {
                    for (var cx = 0; cx < chromaWidth; cx++) {
                        for (var dy = 0; dy < sy; dy++) {
                            var y = Math.min(cy * sy + dy, height - 1);
                            for (var dx = 0; dx < sx; dx++) {
                                var x = Math.min(cx * sx + dx, width - 1);
                                data[o++] = luma[y * lumaStride + x];
                            }
                        }
                        data[o++] = cb[cy * chromaStride + cx];
                        data[o++] = cr[cy * chromaStride + cx];
                    }
                }
                planes = new Plane[]{new Plane(data, chromaWidth, chromaHeight, unit * 8, sx, sy)};
            }
            var matrix = color.matrix();
            var kr = matrix.kr().orElseThrow();
            var kb = matrix.kb().orElseThrow();
            var full = color.range() == ColorRange.FULL;
            var siting = color.chromaSiting();
            var cosited = siting == ChromaSiting.TOP_LEFT || (siting == ChromaSiting.LEFT && sy == 1 && sx == 2);
            var description = new YCbCr(sx, sy, new double[]{kr, 1 - kr - kb, kb},
                    full ? new int[]{0, 255, 128, 255, 128, 255} : new int[]{16, 235, 128, 240, 128, 240},
                    cosited ? 2 : 1);
            return new Samples(width, height, 3, 8, false, 6, new int[0], 0, null, null, description, null, planes);
        }

        /**
         * Builds the samples of a JPEG page: 8-bit gray, or 8-bit RGB that each strip or tile
         * converts to Y'CbCr.
         *
         * @param picture the pixels
         * @param options the encoder settings
         * @return the samples
         */
        private static Samples jpeg(Picture picture, TiffEncoderOptions options) throws MediaException.Unsupported,
                MediaException.CapacityExceeded, InterruptedException {
            var format = options.jpegOptions().chromaFormat();
            var layout = options.layout();
            var rgba = ImageOps.toRgba(picture);
            var gray = format == ChromaFormat.MONOCHROME || layout == TiffEncoderOptions.Layout.GRAY;
            if (!gray && layout == TiffEncoderOptions.Layout.AUTO) {
                gray = isGray(rgba);
            }
            if (gray) {
                var width = rgba.width();
                var height = rgba.height();
                var pixels = rgba.pixels();
                var luma = new byte[Math.multiplyExact(width, height)];
                for (var y = 0; y < height; y++) {
                    for (var x = 0; x < width; x++) {
                        var at = y * rgba.stride() + x * 4;
                        // libjpeg's RGB-to-gray weights, so that the strips code what a JPEG encoder codes
                        luma[y * width + x] = (byte) ((19595 * (pixels[at] & 0xFF) + 38470 * (pixels[at + 1] & 0xFF)
                                + 7471 * (pixels[at + 2] & 0xFF) + 32768) >> 16);
                    }
                }
                return new Samples(width, height, 1, 8, false, 1, new int[0], 0, null, null, null,
                        ChromaFormat.MONOCHROME, new Plane[]{new Plane(luma, width, height, 8, 1, 1)});
            }
            var plain = channels(packed(rgba, TiffEncoderOptions.Layout.RGB), true, false);
            var sx = format == ChromaFormat.YUV444 ? 1 : 2;
            var sy = format == ChromaFormat.YUV420 ? 2 : 1;
            var description = new YCbCr(sx, sy, new double[]{0.299, 0.587, 0.114}, new int[]{0, 255, 128, 255, 128, 255}, 1);
            return new Samples(plain.width(), plain.height(), 3, 8, false, 6, new int[0], 0, null, null, description,
                    format, plain.planes());
        }

        /**
         * {@return whether every pixel of a picture is gray}
         *
         * @param picture the pixels
     * @throws InterruptedException if the thread is interrupted
         */
        private static boolean isGray(RgbaPicture picture) throws InterruptedException {
            var pixels = picture.pixels();
            for (var y = 0; y < picture.height(); y++) {
                ParallelBands.checkStop();
                for (var x = 0; x < picture.width(); x++) {
                    var at = y * picture.stride() + x * 4;
                    if (pixels[at] != pixels[at + 1] || pixels[at] != pixels[at + 2]) {
                        return false;
                    }
                }
            }
            return true;
        }

        /**
         * Copies a plane region into a tightly packed array.
         *
         * @param plane the samples
         * @param stride the distance between rows
         * @param width the samples per row
         * @param height the number of rows
         * @return the packed samples
     * @throws InterruptedException if the thread is interrupted
         */
        private static byte[] tight(byte[] plane, int stride, int width, int height) throws InterruptedException {
            var out = new byte[Math.multiplyExact(width, height)];
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                System.arraycopy(plane, y * stride, out, y * width, width);
            }
            return out;
        }

        /**
         * Builds the samples of a channel picture, as stored.
         *
         * @param picture the pixels
         * @param little whether multi-byte samples are little-endian
         * @param planar whether each sample is written as its own plane
         * @return the samples
         */
        private static Samples channels(ChannelPicture picture, boolean little, boolean planar) {
            return channels(picture, little, planar, picture.bitDepth(), false);
        }

        /**
         * Builds the samples of a channel picture at a depth.
         *
         * <p>An 8 or 16-bit picture is written at its depth or, at 32 bits, widened exactly
         * ({@code v * 16843009} or {@code v * 65537}); a floating-point picture as 32-bit floats, or rounded to
         * 16-bit halves, or widened to 64-bit doubles. Signed integer samples are offset by {@code -2^(n-1)}.
         *
         * @param picture the pixels
         * @param little whether multi-byte samples are little-endian
         * @param planar whether each sample is written as its own plane
         * @param bits the bits per stored sample: the picture's depth, or 32 for an integer picture, or 16 or
         * 64 for a floating-point one
         * @param signed whether integer samples are written signed
         * @return the samples
         */
        private static Samples channels(ChannelPicture picture, boolean little, boolean planar, int bits,
                                        boolean signed) {
            var stored = storedChannels(picture, little, planar);
            if (bits == stored.bits() && !signed) {
                return stored;
            }
            var floating = stored.floating();
            var inBytes = stored.bits() / 8;
            var outBytes = bits / 8;
            var flip = signed ? 1L << (bits - 1) : 0;
            var planes = new Plane[stored.planes().length];
            for (var p = 0; p < planes.length; p++) {
                var source = stored.planes()[p];
                var in = source.data();
                var count = in.length / inBytes;
                var out = new byte[Math.multiplyExact(count, outBytes)];
                for (var i = 0; i < count; i++) {
                    var raw = read(in, i * inBytes, inBytes, little);
                    long value;
                    if (!floating) {
                        var widened = bits == stored.bits() ? raw : inBytes == 1 ? raw * 0x0101_0101L : raw * 0x0001_0001L;
                        value = widened ^ flip;
                    } else if (bits == 16) {
                        value = Float.floatToFloat16(Float.intBitsToFloat((int) raw)) & 0xFFFF;
                    } else {
                        value = Double.doubleToRawLongBits(Float.intBitsToFloat((int) raw));
                    }
                    write(out, i * outBytes, value, outBytes, little);
                }
                planes[p] = new Plane(out, source.unitsWide(), source.unitRows(),
                        source.unitBits() / stored.bits() * bits, 1, 1);
            }
            return new Samples(stored.width(), stored.height(), stored.channels(), bits, floating,
                    stored.photometric(), stored.extras(), stored.inks(), stored.inkNames(), null, null, null, planes,
                    signed && !floating, bits);
        }

        /**
         * Reads one unsigned sample.
         *
         * @param data the samples
         * @param at the index of the first byte
         * @param bytes the size of the sample: 1, 2 or 4
         * @param little whether the sample is little-endian
         * @return the sample
         */
        private static long read(byte[] data, int at, int bytes, boolean little) {
            var value = 0L;
            for (var i = 0; i < bytes; i++) {
                var shift = little ? 8 * i : 8 * (bytes - 1 - i);
                value |= (long) (data[at + i] & 0xFF) << shift;
            }
            return value;
        }

        /**
         * Writes one sample.
         *
         * @param data the destination
         * @param at the index of the first byte
         * @param value the sample; bits above {@code 8 * bytes} are ignored
         * @param bytes the size of the sample: 1, 2, 4 or 8
         * @param little whether the sample is little-endian
         */
        private static void write(byte[] data, int at, long value, int bytes, boolean little) {
            for (var i = 0; i < bytes; i++) {
                var shift = little ? 8 * i : 8 * (bytes - 1 - i);
                data[at + i] = (byte) (value >>> shift);
            }
        }

        /**
         * Builds the samples of a CIE L*a*b* page, as {@link TiffEncoderOptions.Layout#LAB} describes them.
         *
         * @param picture the pixels, read as sRGB
         * @param wide whether the samples have 16 bits rather than 8
         * @param little whether 16-bit samples are little-endian
         * @param planar whether each sample is written as its own plane
         * @return the samples
         */
        private static Samples lab(Picture picture, boolean wide, boolean little, boolean planar)
                throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
            var width = picture.width();
            var height = picture.height();
            var count = Math.multiplyExact(width, height);
            var bytes = wide ? 2 : 1;
            var interleaved = new byte[Math.multiplyExact(count * 3, bytes)];
            var linear = new double[wide ? 65536 : 256];
            for (var i = 0; i < linear.length; i++) {
                linear[i] = srgbToLinear((double) i / (linear.length - 1));
            }
            var rgba = wide ? null : ImageOps.toRgba(picture);
            var rgba16 = !wide ? null : picture instanceof Rgba16Picture deep ? deep : ImageOps.toRgba16(picture);
            var lab = new double[3];
            for (var y = 0; y < height; y++) {
                ParallelBands.checkStop();
                for (var x = 0; x < width; x++) {
                    if (wide) {
                        var at = y * rgba16.stride() + x * 4;
                        var pixels = rgba16.pixels();
                        toLab(linear[pixels[at] & 0xFFFF], linear[pixels[at + 1] & 0xFFFF],
                                linear[pixels[at + 2] & 0xFFFF], lab);
                    } else {
                        var at = y * rgba.stride() + x * 4;
                        var pixels = rgba.pixels();
                        toLab(linear[pixels[at] & 0xFF], linear[pixels[at + 1] & 0xFF], linear[pixels[at + 2] & 0xFF],
                                lab);
                    }
                    var out = (y * width + x) * 3 * bytes;
                    if (wide) {
                        write(interleaved, out, Math.clamp(Math.round(lab[0] * 65535 / 100), 0, 65535), 2, little);
                        write(interleaved, out + 2, Math.clamp(Math.round(lab[1] * 256), -32768, 32767), 2, little);
                        write(interleaved, out + 4, Math.clamp(Math.round(lab[2] * 256), -32768, 32767), 2, little);
                    } else {
                        interleaved[out] = (byte) Math.clamp(Math.round(lab[0] * 255 / 100), 0, 255);
                        interleaved[out + 1] = (byte) Math.clamp(Math.round(lab[1]), -128, 127);
                        interleaved[out + 2] = (byte) Math.clamp(Math.round(lab[2]), -128, 127);
                    }
                }
            }
            var bits = 8 * bytes;
            Plane[] planes;
            if (planar) {
                planes = new Plane[3];
                for (var p = 0; p < 3; p++) {
                    var plane = new byte[count * bytes];
                    for (var i = 0; i < count; i++) {
                        System.arraycopy(interleaved, (i * 3 + p) * bytes, plane, i * bytes, bytes);
                    }
                    planes[p] = new Plane(plane, width, height, bits, 1, 1);
                }
            } else {
                planes = new Plane[]{new Plane(interleaved, width, height, 3 * bits, 1, 1)};
            }
            return new Samples(width, height, 3, bits, false, 8, new int[0], 0, null, null, null, null, planes);
        }

        /**
         * Undoes the sRGB transfer function of IEC 61966-2-1.
         *
         * @param value the encoded value, from 0 to 1
         * @return the linear value
         */
        private static double srgbToLinear(double value) {
            return value <= 0.04045 ? value / 12.92 : StrictMath.pow((value + 0.055) / 1.055, 2.4);
        }

        /**
         * Converts linear sRGB to CIE L*a*b* relative to the D65 white of the sRGB primaries (CIE 15:2004,
         * section 8.2.1).
         *
         * @param r the linear red
         * @param g the linear green
         * @param b the linear blue
         * @param lab receives {@code L*}, {@code a*} and {@code b*}
         */
        private static void toLab(double r, double g, double b, double[] lab) {
            var x = (SRGB_TO_XYZ[0] * r + SRGB_TO_XYZ[1] * g + SRGB_TO_XYZ[2] * b) / D65_X;
            var y = SRGB_TO_XYZ[3] * r + SRGB_TO_XYZ[4] * g + SRGB_TO_XYZ[5] * b;
            var z = (SRGB_TO_XYZ[6] * r + SRGB_TO_XYZ[7] * g + SRGB_TO_XYZ[8] * b) / D65_Z;
            var fx = labF(x);
            var fy = labF(y);
            var fz = labF(z);
            lab[0] = 116 * fy - 16;
            lab[1] = 500 * (fx - fy);
            lab[2] = 200 * (fy - fz);
        }

        /**
         * Applies the L*a*b* companding function of CIE 15:2004.
         *
         * @param t a tristimulus value relative to the white
         * @return {@code f(t)}
         */
        private static double labF(double t) {
            var delta = 6.0 / 29;
            return t > delta * delta * delta ? StrictMath.cbrt(t) : t / (3 * delta * delta) + 4.0 / 29;
        }

        /**
         * Builds the samples of a JPEG page that the abbreviated path of {@code JpegWriter} cannot code: 12-bit
         * gray or Y'CbCr, or 8 or 12-bit RGB or CMYK, each strip or tile a complete JPEG stream.
         *
         * @param picture the pixels
         * @param options the encoder settings
         * @param little whether 16-bit samples are little-endian
         * @return the samples, of 16 bits for 12-bit streams
         */
        private static Samples generalJpeg(Picture picture, TiffEncoderOptions options, boolean little)
                throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
            var jpeg = options.jpegOptions();
            var precision = jpeg.precision().orElse(8);
            var wide = precision == 12;
            var space = jpeg.colorSpace();
            var format = jpeg.chromaFormat();
            if (space == JpegEncoderOptions.ColorSpace.CMYK) {
                ChannelPicture source = picture instanceof ChannelPicture channels
                        && channels.layout().equals(PixelLayout.CMYK) ? channels
                        : wide ? packed16(ImageOps.toRgba16(picture), TiffEncoderOptions.Layout.CMYK)
                        : packed(ImageOps.toRgba(picture), TiffEncoderOptions.Layout.CMYK);
                var samples = channels(wide ? ImageOps.toChannel16(source) : ImageOps.toChannel8(source), little,
                        false);
                return withJpeg(samples, ChromaFormat.YUV444, null, precision);
            }
            var gray = space == JpegEncoderOptions.ColorSpace.YCBCR && (format == ChromaFormat.MONOCHROME
                    || options.layout() == TiffEncoderOptions.Layout.GRAY
                    || (options.layout() == TiffEncoderOptions.Layout.AUTO && isGray(ImageOps.toRgba(picture))));
            var layout = gray ? TiffEncoderOptions.Layout.GRAY : TiffEncoderOptions.Layout.RGB;
            var source = wide ? packed16(picture instanceof Rgba16Picture deep ? deep : ImageOps.toRgba16(picture),
                    layout) : packed(ImageOps.toRgba(picture), layout);
            var samples = channels(source, little, false);
            if (gray) {
                return withJpeg(samples, ChromaFormat.MONOCHROME, null, precision);
            }
            if (space == JpegEncoderOptions.ColorSpace.RGB) {
                return withJpeg(samples, ChromaFormat.YUV444, null, precision);
            }
            var sx = format == ChromaFormat.YUV444 ? 1 : 2;
            var sy = format == ChromaFormat.YUV420 ? 2 : 1;
            var max = (1 << precision) - 1;
            var half = 1 << (precision - 1);
            var description = new YCbCr(sx, sy, new double[]{0.299, 0.587, 0.114},
                    new int[]{0, max, half, max, half, max}, 1);
            return withJpeg(samples, format, description, precision);
        }

        /**
         * Marks samples as the source of JPEG streams.
         *
         * @param samples the samples of the strips or tiles before coding
         * @param format the chroma layout of the streams
         * @param ycbcr the Y'CbCr description of a Y'CbCr page, or {@code null}
         * @param precision the bits per sample of the streams
         * @return the samples
         */
        private static Samples withJpeg(Samples samples, ChromaFormat format, YCbCr ycbcr, int precision) {
            return new Samples(samples.width(), samples.height(), samples.channels(), samples.bits(), false,
                    ycbcr != null ? 6 : samples.photometric(), samples.extras(), 0, null, null, ycbcr, format,
                    samples.planes(), false, precision);
        }

        /**
         * Builds the samples of a channel picture, as stored.
         *
         * @param picture the pixels
         * @param little whether multi-byte samples are little-endian
         * @param planar whether each sample is written as its own plane
         * @return the samples
         */
        private static Samples storedChannels(ChannelPicture picture, boolean little, boolean planar) {
            var width = picture.width();
            var height = picture.height();
            var layout = picture.layout();
            var count = layout.count();
            var colors = layout.colorChannels();
            var model = layout.colorModel();
            var photometric = switch (model) {
                case GRAY -> 1;
                case RGB -> 2;
                default -> 5;
            };
            var inks = 0;
            String inkNames = null;
            if (model == ColorModel.INK) {
                inks = colors;
                var names = new StringBuilder();
                var named = false;
                for (var i = 0; i < colors; i++) {
                    var name = layout.channel(i).name();
                    var end = name.indexOf(0);
                    if (end >= 0) {
                        name = name.substring(0, end);
                    }
                    named |= !name.isEmpty();
                    names.append(name).append('\0');
                }
                inkNames = named ? names.substring(0, names.length() - 1) : null;
            }
            var extras = new int[count - colors];
            for (var i = colors; i < count; i++) {
                extras[i - colors] = switch (layout.channel(i).type()) {
                    case PREMULTIPLIED_ALPHA -> 1;
                    case ALPHA -> 2;
                    default -> 0;
                };
            }
            var bits = picture.bitDepth();
            var bytes = bits / 8;
            var separate = planar && count > 1;
            var planeCount = separate ? count : 1;
            var perPixel = separate ? 1 : count;
            var datas = new byte[planeCount][Math.multiplyExact(Math.multiplyExact(width * perPixel, height), bytes)];
            var stride = picture.stride();
            var rowSamples = width * count;
            for (var plane = 0; plane < planeCount; plane++) {
                var data = datas[plane];
                var first = separate ? plane : 0;
                var step = separate ? count : 1;
                var out = 0;
                switch (picture) {
                    case Channel8Picture eight when !separate -> {
                        for (var y = 0; y < height; y++, out += rowSamples) {
                            System.arraycopy(eight.pixels(), y * stride, data, out, rowSamples);
                        }
                    }
                    case Channel8Picture eight -> {
                        var pixels = eight.pixels();
                        for (var y = 0; y < height; y++) {
                            for (int i = y * stride + first, end = y * stride + rowSamples; i < end; i += step) {
                                data[out++] = pixels[i];
                            }
                        }
                    }
                    case Channel16Picture sixteen -> {
                        var pixels = sixteen.pixels();
                        for (var y = 0; y < height; y++) {
                            for (int i = y * stride + first, end = y * stride + rowSamples; i < end; i += step) {
                                put16(data, out, pixels[i] & 0xFFFF, little);
                                out += 2;
                            }
                        }
                    }
                    case ChannelFloatPicture floating -> {
                        var pixels = floating.pixels();
                        for (var y = 0; y < height; y++) {
                            for (int i = y * stride + first, end = y * stride + rowSamples; i < end; i += step) {
                                var value = Float.floatToRawIntBits(pixels[i]);
                                put16(data, out, little ? value & 0xFFFF : value >>> 16, little);
                                put16(data, out + 2, little ? value >>> 16 : value & 0xFFFF, little);
                                out += 4;
                            }
                        }
                    }
                }
            }
            var planes = new Plane[planeCount];
            for (var p = 0; p < planeCount; p++) {
                planes[p] = new Plane(datas[p], width, height, perPixel * bits, 1, 1);
            }
            return new Samples(width, height, count, bits, picture instanceof ChannelFloatPicture, photometric,
                    extras, inks, inkNames, null, null, null, planes);
        }

        /**
         * Computes the BT.601 luma of an RGB value with 8-bit fixed-point weights, exact for gray.
         *
         * @param r the red value
         * @param g the green value
         * @param b the blue value
         * @return the luma
         */
        private static int luma(int r, int g, int b) {
            return (77 * r + 150 * g + 29 * b + 128) >> 8;
        }

        /**
         * Writes one 16-bit sample.
         *
         * @param data the destination
         * @param at the index of the sample
         * @param value the sample
         * @param little whether the sample is little-endian
         */
        private static void put16(byte[] data, int at, int value, boolean little) {
            if (little) {
                data[at] = (byte) value;
                data[at + 1] = (byte) (value >>> 8);
            } else {
                data[at] = (byte) (value >>> 8);
                data[at + 1] = (byte) value;
            }
        }

        /**
         * {@return whether interleaved samples are grouped into subsampled Y'CbCr data units}
         */
        boolean subsampledUnits() {
            return ycbcr != null && jpeg == null && planes.length == 1 && (ycbcr.subsampleX() != 1
                    || ycbcr.subsampleY() != 1);
        }

        /**
         * {@return the bytes of one row of pixels over all planes, for sizing automatic strips}
         */
        long pixelRowBytes() {
            var total = 0L;
            for (var plane : planes) {
                total += (plane.rowBytes() + plane.subsampleY() - 1) / plane.subsampleY();
            }
            return total;
        }
    }

    /**
     * Describes the Y'CbCr samples of a page.
     *
     * @param subsampleX the horizontal chroma subsampling, 1 or 2
     * @param subsampleY the vertical chroma subsampling, 1 or 2
     * @param coefficients the luma weights of red, green and blue
     * @param referenceBlackWhite the reference black and white of Y', Cb and Cr
     * @param positioning the {@code YCbCrPositioning}: 1 for centered, 2 for cosited
     */
    private record YCbCr(int subsampleX, int subsampleY, double[] coefficients, int[] referenceBlackWhite,
                         int positioning) {
    }

    /**
     * Holds the compressed strips or tiles of one page.
     *
     * @param data the compressed strips or tiles, plane by plane, in order
     * @param chunkWidth the tile width, or the image width for strips
     * @param chunkHeight the tile height, or the rows per strip
     * @param tiled whether the chunks are tiles
     * @param predictor the {@code Predictor} code applied, 1 for none
     * @param jpegTables the {@code JPEGTables} stream, or {@code null}
     */
    private record Chunks(byte[][] data, int chunkWidth, int chunkHeight, boolean tiled, int predictor,
                          byte[] jpegTables) {
    }

    /**
     * Cuts a page into strips or tiles and compresses them.
     *
     * @param page the samples
     * @param pageOptions the settings of the page
     * @return the compressed chunks
     * @throws MediaException.CapacityExceeded if the output exceeds the largest Java array
     * @throws InterruptedException if the call was interrupted
     */
    private Chunks compress(Samples page, TiffEncoderOptions pageOptions)
            throws MediaException.CapacityExceeded, InterruptedException {
        var compression = pageOptions.compression();
        var tiled = pageOptions.tileWidth().isPresent();
        var codec = compression == TiffCompression.JPEG;
        int chunkWidth;
        int chunkHeight;
        if (tiled) {
            chunkWidth = pageOptions.tileWidth().getAsInt();
            chunkHeight = pageOptions.tileHeight().getAsInt();
        } else {
            chunkWidth = page.width();
            var group = page.jpeg() != null ? 8 * (page.jpeg() == ChromaFormat.YUV420 ? 2 : 1)
                    : page.ycbcr() != null ? page.ycbcr().subsampleY() : 1;
            var rows = pageOptions.rawRowsPerStrip();
            var automatic = (int) Math.max(1, STRIP_BYTES / Math.max(1, page.pixelRowBytes()));
            automatic = Math.max(group, automatic / group * group);
            chunkHeight = Math.min(page.height(), rows > 0 ? rows : automatic);
        }
        var across = (page.width() + chunkWidth - 1) / chunkWidth;
        var down = (page.height() + chunkHeight - 1) / chunkHeight;
        var perPlane = Math.multiplyExact(across, down);
        var count = Math.multiplyExact(perPlane, page.planes().length);
        var lossless = compression == TiffCompression.LZW || compression == TiffCompression.DEFLATE;
        var predictor = 1;
        if (lossless && pageOptions.predictor() == TiffPredictor.HORIZONTAL && !page.floating() && page.bits() >= 8
                && page.photometric() != 3 && !page.subsampledUnits()) {
            predictor = 2;
        } else if (lossless && pageOptions.predictor() == TiffPredictor.FLOATING_POINT && page.floating()) {
            predictor = 3;
        }
        var predictorCode = predictor;
        var stride = page.planes().length > 1 ? 1 : page.channels();
        var jpeg = pageOptions.jpegOptions();
        var generalJpeg = page.completeJpegStreams();
        var jpegTables = page.jpeg() == null || generalJpeg ? null
                : JpegWriter.tables(jpeg.quality(), page.jpeg(), !jpeg.optimizeHuffman());
        var jpegStreamOptions = generalJpeg ? jpegStreamOptions(page, jpeg) : null;
        var data = new byte[count][];
        var bands = ParallelBands.bands(count, (long) page.width() * page.height() * page.channels());
        ParallelBands.runInterruptibly(bands, band -> {
            var lzw = compression == TiffCompression.LZW ? new LzwEncoder() : null;
            byte[] scratch = null;
            var first = ParallelBands.start(band, bands, count);
            var last = ParallelBands.start(band + 1, bands, count);
            for (var index = first; index < last; index++) {
                ParallelBands.checkStop();
                var plane = page.planes()[index / perPlane];
                var local = index % perPlane;
                var x0 = (local % across) * chunkWidth;
                var y0 = (local / across) * chunkHeight;
                var pixelRows = tiled ? chunkHeight : Math.min(chunkHeight, page.height() - y0);
                var units = (chunkWidth + plane.subsampleX() - 1) / plane.subsampleX();
                var rows = (pixelRows + plane.subsampleY() - 1) / plane.subsampleY();
                var unitX = x0 / plane.subsampleX();
                var unitY = y0 / plane.subsampleY();
                var chunkRow = (int) (((long) units * plane.unitBits() + 7) / 8);
                var chunk = new byte[Math.multiplyExact(chunkRow, rows)];
                var copyRows = Math.min(rows, plane.unitRows() - unitY);
                var copyUnits = Math.min(units, plane.unitsWide() - unitX);
                var copyBytes = (int) (((long) copyUnits * plane.unitBits() + 7) / 8);
                var source = (int) ((long) unitX * plane.unitBits() / 8);
                var rowBytes = plane.rowBytes();
                for (var row = 0; row < copyRows; row++) {
                    System.arraycopy(plane.data(), (unitY + row) * rowBytes + source, chunk, row * chunkRow, copyBytes);
                }
                if (codec) {
                    replicateEdges(chunk, chunkRow, rows, copyRows, copyBytes, plane.unitBits() / 8);
                }
                if (predictorCode == 2) {
                    Predictor.applyHorizontal(chunk, 0, chunkRow, rows, stride, units, page.bits() / 8, little);
                } else if (predictorCode == 3) {
                    var sampleBytes = page.bits() / 8;
                    var needed = units * stride * sampleBytes;
                    if (scratch == null || scratch.length < needed) {
                        scratch = new byte[needed];
                    }
                    Predictor.applyFloatingPoint(chunk, 0, chunkRow, rows, stride, units * stride, sampleBytes, little,
                            scratch);
                }
                data[index] = switch (compression) {
                    case PACKBITS -> PackBits.encode(chunk, 0, chunkRow, rows);
                    case LZW -> lzw.encode(chunk, 0, chunk.length);
                    case DEFLATE -> ZlibDeflater.zlib(chunk, 0, chunk.length, pageOptions.compressionLevel());
                    case JPEG -> generalJpeg ? jpegStream(chunk, units, rows, page, jpegStreamOptions)
                            : abbreviatedJpeg(rgba(chunk, units, rows, page.channels()), page.jpeg(), jpeg);
                    default -> chunk;
                };
            }
        });
        return new Chunks(data, chunkWidth, chunkHeight, tiled, predictorCode, jpegTables);
    }

    /**
     * Returns the settings of the complete JPEG streams of a page that the abbreviated path cannot code.
     *
     * @param page the samples
     * @param jpeg the JPEG settings of the page
     * @return the settings, without metadata, a color profile or a JFIF density
     */
    private static JpegEncoderOptions jpegStreamOptions(Samples page, JpegEncoderOptions jpeg) {
        var space = page.photometric() == 2 ? JpegEncoderOptions.ColorSpace.RGB
                : page.photometric() == 5 ? JpegEncoderOptions.ColorSpace.CMYK : JpegEncoderOptions.ColorSpace.YCBCR;
        return JpegEncoderOptions.builder().quality(jpeg.quality()).optimizeHuffman(jpeg.optimizeHuffman())
                .restartInterval(jpeg.restartInterval()).colorSpace(space).chromaFormat(page.jpeg())
                .precision(page.codedBits()).build();
    }

    /**
     * Codes one strip or tile as a complete JPEG stream (TIFF Technical Note 2 allows a stream that carries
     * its own tables), with the components holding the TIFF samples: gray or RGB coded as Y'CbCr for a
     * Y'CbCr page, and RGB or CMYK coded without a color transform. Like libtiff, the stream carries no JFIF
     * or Adobe marker; CMYK components hold the ink amounts as TIFF stores them, not inverted as the Adobe
     * convention stores them.
     *
     * @param chunk the samples of the strip or tile, 8 or 16 bits each in the file byte order
     * @param width the width of the strip or tile
     * @param rows the height of the strip or tile
     * @param page the samples of the page
     * @param options the settings of the streams
     * @return the stream
     * @throws InterruptedException if the call was interrupted
     */
    private byte[] jpegStream(byte[] chunk, int width, int rows, Samples page, JpegEncoderOptions options)
            throws InterruptedException {
        var channels = page.channels();
        var count = width * rows * channels;
        var cmyk = page.photometric() == 5;
        Picture picture;
        if (page.bits() == 16) {
            var samples = new short[count];
            for (var i = 0; i < count; i++) {
                var at = i * 2;
                var value = little ? (chunk[at] & 0xFF) | (chunk[at + 1] & 0xFF) << 8
                        : (chunk[at] & 0xFF) << 8 | (chunk[at + 1] & 0xFF);
                // the JPEG encoder stores ink amounts inverted, as the Adobe convention does: invert them first
                samples[i] = (short) (cmyk ? 0xFFFF - value : value);
            }
            picture = cmyk ? Channel16Picture.of(width, rows, width * 4, samples, PixelLayout.CMYK)
                    : rgba16(samples, width, rows, channels);
        } else if (cmyk) {
            var samples = new byte[count];
            for (var i = 0; i < count; i++) {
                samples[i] = (byte) ~chunk[i];
            }
            picture = Channel8Picture.of(width, rows, width * 4, samples, PixelLayout.CMYK);
        } else {
            picture = rgba(chunk, width, rows, channels);
        }
        try {
            return withoutApplicationSegments(JpegEncoding.encode(picture, options));
        } catch (MediaException.Unsupported | MediaException.CapacityExceeded exception) {
            throw new AssertionError("a strip of RGB or CMYK samples is coded as it is, without metadata or a color"
                    + " profile", exception);
        }
    }

    /**
     * Codes one strip or tile of a Y'CbCr page as an abbreviated JPEG stream, whose tables the page's
     * {@code JPEGTables} field holds.
     *
     * @param picture the samples of the strip or tile
     * @param format the subsampling of the page
     * @param jpeg the JPEG settings of the page
     * @return the stream
     * @throws InterruptedException if the call was interrupted
     */
    private static byte[] abbreviatedJpeg(RgbaPicture picture, ChromaFormat format, JpegEncoderOptions jpeg)
            throws InterruptedException {
        try {
            return JpegWriter.encodeAbbreviated(picture, jpeg.quality(), format, jpeg.optimizeHuffman(),
                    jpeg.restartInterval());
        } catch (MediaException.Unsupported | MediaException.CapacityExceeded exception) {
            throw new AssertionError("an RGBA strip is coded as it is, without a color profile", exception);
        }
    }

    /**
     * Builds a 16-bit RGBA picture from gray or RGB samples.
     *
     * @param samples the samples, interleaved
     * @param width the width in pixels
     * @param rows the height
     * @param channels 1 for gray, 3 for RGB
     * @return the opaque picture
     */
    private static Rgba16Picture rgba16(short[] samples, int width, int rows, int channels) {
        var pixels = new short[width * rows * 4];
        for (var i = 0; i < width * rows; i++) {
            for (var c = 0; c < 3; c++) {
                pixels[i * 4 + c] = samples[i * channels + (channels == 1 ? 0 : c)];
            }
            pixels[i * 4 + 3] = (short) 0xFFFF;
        }
        return Rgba16Picture.of(width, rows, width * 4, pixels, false);
    }

    /**
     * Removes the application segments ({@code APP0} to {@code APP15}) of a JPEG stream, as libtiff writes its
     * streams without them.
     *
     * @param stream a JPEG stream starting with {@code SOI}
     * @return the stream without the segments before its first scan
     */
    private static byte[] withoutApplicationSegments(byte[] stream) {
        var out = new java.io.ByteArrayOutputStream(stream.length);
        out.write(stream, 0, 2);
        var at = 2;
        while (at + 4 <= stream.length && (stream[at] & 0xFF) == 0xFF) {
            var marker = stream[at + 1] & 0xFF;
            if (marker == 0xDA) {
                break;
            }
            var length = 2 + ((stream[at + 2] & 0xFF) << 8 | (stream[at + 3] & 0xFF));
            if (marker < 0xE0 || marker > 0xEF) {
                out.write(stream, at, length);
            }
            at += length;
        }
        out.write(stream, at, stream.length - at);
        return out.toByteArray();
    }

    /**
     * Fills the part of a strip or tile beyond the image with copies of its last column and row.
     *
     * @param chunk the samples of the strip or tile
     * @param chunkRow the size of one row
     * @param rows the number of rows
     * @param copyRows the number of rows inside the image, at least 1
     * @param copyBytes the size of the part of a row inside the image, at least one pixel
     * @param bytesPerPixel the size of one pixel
     */
    private static void replicateEdges(byte[] chunk, int chunkRow, int rows, int copyRows, int copyBytes,
                                       int bytesPerPixel) {
        if (copyBytes < chunkRow) {
            for (var row = 0; row < copyRows; row++) {
                var start = row * chunkRow;
                var last = start + copyBytes - bytesPerPixel;
                for (var at = start + copyBytes; at < start + chunkRow; at += bytesPerPixel) {
                    System.arraycopy(chunk, last, chunk, at, bytesPerPixel);
                }
            }
        }
        for (var row = copyRows; row < rows; row++) {
            System.arraycopy(chunk, (copyRows - 1) * chunkRow, chunk, row * chunkRow, chunkRow);
        }
    }

    /**
     * Wraps one strip or tile of 8-bit gray, RGB or RGBA samples as an RGBA picture.
     *
     * @param chunk the interleaved samples
     * @param width the width of the strip or tile
     * @param rows the number of rows
     * @param channels the samples per pixel, 1, 3 or 4
     * @return the picture, sharing {@code chunk} when it holds RGBA
     */
    private static RgbaPicture rgba(byte[] chunk, int width, int rows, int channels) {
        if (channels == 4) {
            return RgbaPicture.of(width, rows, width * 4, chunk, true);
        }
        var pixels = new byte[width * rows * 4];
        for (int i = 0, o = 0; o < pixels.length; i += channels, o += 4) {
            pixels[o] = chunk[i];
            pixels[o + 1] = chunk[i + (channels == 3 ? 1 : 0)];
            pixels[o + 2] = chunk[i + (channels == 3 ? 2 : 0)];
            pixels[o + 3] = (byte) 0xFF;
        }
        return RgbaPicture.of(width, rows, width * 4, pixels, false);
    }

    /**
     * Builds the directory of a page or of one of its reduced-resolution levels.
     *
     * <p>A level's directory has {@code NewSubfileType} 1 and describes its samples only: the metadata,
     * orientation, density, georeferencing and extra entries of the settings are the page's.
     *
     * @param encoded the samples and compressed chunks
     * @param offsets the offset of each chunk
     * @param counts the size of each chunk
     * @param pageOptions the settings of the page
     * @return the directory
     */
    private IfdBuilder directory(Encoded encoded, long[] offsets, long[] counts, TiffEncoderOptions pageOptions) {
        var page = encoded.samples();
        var chunks = encoded.chunks();
        var level = encoded.level();
        var directory = new IfdBuilder(little, big);
        var exif = level ? null : pageOptions.exif().orElse(null);
        if (exif != null) {
            TiffExifWriter.write(exif, directory, little, big);
        }
        if (level) {
            directory.longs(TiffTags.NEW_SUBFILE_TYPE, 1);
        }
        directory.longs(TiffTags.IMAGE_WIDTH, page.width());
        directory.longs(TiffTags.IMAGE_LENGTH, page.height());
        var bits = new int[page.channels()];
        Arrays.fill(bits, page.codedBits());
        directory.shorts(TiffTags.BITS_PER_SAMPLE, bits);
        directory.shorts(TiffTags.COMPRESSION, pageOptions.compression().code());
        directory.shorts(TiffTags.PHOTOMETRIC, page.photometric());
        var orientation = level ? Optional.<Orientation>empty() : pageOptions.orientation();
        if (orientation.isPresent()) {
            directory.shorts(TiffTags.ORIENTATION, orientation.get().exifCode());
        } else if (exif != null) {
            TiffExifWriter.copy(exif, TiffTags.ORIENTATION, directory, little);
        }
        directory.shorts(TiffTags.SAMPLES_PER_PIXEL, page.channels());
        var density = pageOptions.density().orElse(null);
        if (level) {
            // a level's resolution is not the page's; GDAL writes none for its overviews
        } else if (density != null) {
            var unit = switch (density.unit()) {
                case ASPECT_RATIO -> 1;
                case DOTS_PER_INCH -> 2;
                case DOTS_PER_CENTIMETER -> 3;
                case DOTS_PER_METER -> {
                    density = density.to(PixelDensity.Unit.DOTS_PER_CENTIMETER);
                    yield 3;
                }
            };
            var x = rational(density.horizontal());
            var y = rational(density.vertical());
            directory.rational(TiffTags.X_RESOLUTION, x[0], x[1]);
            directory.rational(TiffTags.Y_RESOLUTION, y[0], y[1]);
            directory.shorts(TiffTags.RESOLUTION_UNIT, unit);
        } else if (exif == null || !TiffExifWriter.copy(exif, TiffTags.X_RESOLUTION, directory, little)
                || !TiffExifWriter.copy(exif, TiffTags.Y_RESOLUTION, directory, little)) {
            directory.rational(TiffTags.X_RESOLUTION, 72, 1);
            directory.rational(TiffTags.Y_RESOLUTION, 72, 1);
            directory.shorts(TiffTags.RESOLUTION_UNIT, 2);
        } else if (!TiffExifWriter.copy(exif, TiffTags.RESOLUTION_UNIT, directory, little)) {
            directory.shorts(TiffTags.RESOLUTION_UNIT, 2);
        }
        directory.shorts(TiffTags.PLANAR_CONFIGURATION, page.planes().length > 1 ? 2 : 1);
        if (chunks.predictor() != 1) {
            directory.shorts(TiffTags.PREDICTOR, chunks.predictor());
        }
        if (page.colorMap() != null) {
            directory.shorts(TiffTags.COLOR_MAP, page.colorMap());
        }
        if (page.photometric() == 5) {
            directory.shorts(TiffTags.INK_SET, page.inks() > 0 ? 2 : 1);
            if (page.inks() > 0) {
                directory.shorts(TiffTags.NUMBER_OF_INKS, page.inks());
            }
            if (page.inkNames() != null) {
                directory.ascii(TiffTags.INK_NAMES, page.inkNames());
            }
        }
        if (page.extras().length > 0) {
            directory.shorts(TiffTags.EXTRA_SAMPLES, page.extras());
        }
        if (page.floating() || page.signed()) {
            var formats = new int[page.channels()];
            Arrays.fill(formats, page.floating() ? 3 : 2);
            directory.shorts(TiffTags.SAMPLE_FORMAT, formats);
        }
        if (page.photometric() == 8) {
            var x = rational(D65_X / (D65_X + 1 + D65_Z));
            var y = rational(1 / (D65_X + 1 + D65_Z));
            directory.rationals(TiffTags.WHITE_POINT, x[0], x[1], y[0], y[1]);
        }
        if (chunks.tiled()) {
            directory.longs(TiffTags.TILE_WIDTH, chunks.chunkWidth());
            directory.longs(TiffTags.TILE_LENGTH, chunks.chunkHeight());
            directory.offsets(TiffTags.TILE_OFFSETS, offsets);
            directory.offsets(TiffTags.TILE_BYTE_COUNTS, counts);
        } else {
            directory.longs(TiffTags.ROWS_PER_STRIP, chunks.chunkHeight());
            directory.offsets(TiffTags.STRIP_OFFSETS, offsets);
            directory.offsets(TiffTags.STRIP_BYTE_COUNTS, counts);
        }
        if (chunks.jpegTables() != null) {
            directory.undefined(TiffTags.JPEG_TABLES, chunks.jpegTables());
        }
        var ycbcr = page.ycbcr();
        if (ycbcr != null) {
            var coefficients = new long[6];
            for (var i = 0; i < 3; i++) {
                var value = rational(ycbcr.coefficients()[i]);
                coefficients[2 * i] = value[0];
                coefficients[2 * i + 1] = value[1];
            }
            directory.rationals(TiffTags.Y_CB_CR_COEFFICIENTS, coefficients);
            directory.shorts(TiffTags.Y_CB_CR_SUBSAMPLING, ycbcr.subsampleX(), ycbcr.subsampleY());
            directory.shorts(TiffTags.Y_CB_CR_POSITIONING, ycbcr.positioning());
            var reference = new long[12];
            for (var i = 0; i < 6; i++) {
                reference[2 * i] = ycbcr.referenceBlackWhite()[i];
                reference[2 * i + 1] = 1;
            }
            directory.rationals(TiffTags.REFERENCE_BLACK_WHITE, reference);
        }
        if (level) {
            return directory;
        }
        var xmp = pageOptions.xmp();
        if (xmp.isPresent()) {
            var packet = xmp.get().toBytes();
            directory.raw(TiffTags.XMP, 1, packet.length, packet);
        }
        var iptc = pageOptions.iptc();
        if (iptc.isPresent()) {
            var record = iptc.get().toBytes();
            var padded = Arrays.copyOf(record, (record.length + 3) & ~3);
            directory.raw(TiffTags.IPTC, 4, padded.length / 4, padded);
        }
        var profile = pageOptions.iccProfileBytes();
        if (profile != null) {
            directory.undefined(TiffTags.ICC_PROFILE, profile);
        }
        var geoTiff = pageOptions.geoTiff();
        if (geoTiff.isPresent()) {
            for (var tag : geoTiff.get().toTags()) {
                put(directory, tag);
            }
        }
        for (var tag : pageOptions.tags()) {
            put(directory, tag);
        }
        return directory;
    }

    /**
     * Adds an entry to a directory in the file's byte order.
     *
     * @param directory the directory the entry is added to
     * @param tag the entry
     */
    private void put(IfdBuilder directory, TiffTag tag) {
        directory.raw(tag.number(), tag.type().code(), tag.count(), tag.stored(little));
    }

    /**
     * Approximates a positive number by a fraction of 32-bit unsigned terms, by continued
     * fractions.
     *
     * @param value the number, positive and finite
     * @return the numerator and the denominator, both positive
     */
    static long[] rational(double value) {
        var limit = 0xFFFF_FFFFL;
        if (value >= limit) {
            return new long[]{limit, 1};
        }
        if (value == Math.rint(value)) {
            return new long[]{(long) value, 1};
        }
        long p0 = 0;
        long q0 = 1;
        long p1 = 1;
        long q1 = 0;
        var x = value;
        long bestP = Math.round(value);
        long bestQ = 1;
        for (var i = 0; i < 64; i++) {
            var a = (long) Math.floor(x);
            var p2 = a * p1 + p0;
            var q2 = a * q1 + q0;
            if (p2 > limit || q2 > limit) {
                break;
            }
            bestP = p2;
            bestQ = q2;
            if ((double) p2 / q2 == value) {
                break;
            }
            var fraction = x - a;
            if (fraction == 0) {
                break;
            }
            x = 1 / fraction;
            p0 = p1;
            q0 = q1;
            p1 = p2;
            q1 = q2;
        }
        // a value below 2^-32 keeps the smallest positive fraction rather than becoming zero
        return bestP == 0 ? new long[]{1, limit} : new long[]{bestP, bestQ};
    }

    /**
     * Builds the {@code GDAL_STRUCTURAL_METADATA} block of a Cloud Optimized GeoTIFF.
     *
     * @return the ASCII bytes
     */
    private static byte[] cogStructuralMetadata() {
        var body = "LAYOUT=IFDS_BEFORE_DATA\nBLOCK_ORDER=ROW_MAJOR\nBLOCK_LEADER=SIZE_AS_UINT4\n"
                + "BLOCK_TRAILER=LAST_4_BYTES_REPEATED\nKNOWN_INCOMPATIBLE_EDITION=NO\n ";
        var text = String.format("GDAL_STRUCTURAL_METADATA_SIZE=%06d bytes\n", body.length()) + body;
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Writes the file header.
     *
     * @param firstDirectory the offset of the first directory
     */
    private <X extends Exception, Y extends Exception> void writeHeader(Output<X, Y> out, long firstDirectory)
            throws X, Y {
        var header = new byte[big ? 16 : 8];
        header[0] = header[1] = (byte) (little ? 'I' : 'M');
        put(header, 2, big ? 43 : 42, 2);
        if (big) {
            put(header, 4, 8, 2);
            put(header, 8, firstDirectory, 8);
        } else {
            put(header, 4, firstDirectory, 4);
        }
        write(out, header);
    }

    /**
     * Throws when a write to the sink did not end.
     *
     * @throws IllegalStateException if an earlier call failed, or was interrupted, while it wrote
     */
    private void checkWritten() {
        if (writing) {
            throw new IllegalStateException("the TIFF file is incomplete: an earlier write to the sink did not end");
        }
    }

    /**
     * Requires an offset to fit a classic file.
     *
     * @param end the offset of the end of the data
     * @throws MediaException.CapacityExceeded if a classic file cannot address it
     */
    private void checkOffset(long end) throws MediaException.CapacityExceeded {
        if (!big && end > 0xFFFF_FFFFL) {
            throw new MediaException.CapacityExceeded("the TIFF file exceeds 4 GiB; write a BigTIFF instead");
        }
    }

    /**
     * Writes bytes to the output.
     *
     * @param out the output of the file
     * @param bytes the bytes to write
     */
    private <X extends Exception, Y extends Exception> void write(Output<X, Y> out, byte[] bytes) throws X, Y {
        writing = true;
        out.write(bytes, 0, bytes.length);
        position += bytes.length;
    }

    /**
     * Writes an unsigned value in the file's byte order.
     *
     * @param out the destination
     * @param at the index of the first byte
     * @param value the number to store
     * @param bytes the number of bytes
     */
    private void put(byte[] out, int at, long value, int bytes) {
        for (var i = 0; i < bytes; i++) {
            var shift = little ? 8 * i : 8 * (bytes - 1 - i);
            out[at + i] = (byte) (value >>> shift);
        }
    }
}

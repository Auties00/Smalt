/* Ports libavif (src/write.c: avifEncoderAddImage, avifEncoderFinish, avifSetTileConfiguration,
   avifEncoderCreateBitDepthExtensionItems and avifEncoderCreateSatoImage; src/sampletransform.c:
   avifSampleTransformRecipeToExpression). Copyright 2019 Joe Drago, 2024 Google LLC; BSD 2-Clause License.
   Modified for Smalt. */
package com.github.auties00.smalt.image.avif.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorModel;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.avif.AvifAuxiliaryPicture;
import com.github.auties00.smalt.image.avif.AvifBitDepthExtension;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.heif.EncodeImage;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.heif.HeifSampleTransform;
import com.github.auties00.smalt.internal.heif.HeifWriter;
import com.github.auties00.smalt.internal.heif.MinimizedImageWriter;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.av1.internal.DequantTables;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.StillFrameEncoder;
import com.github.auties00.smalt.video.av1.internal.encoder.StillSettings;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Encodes still pictures as an AVIF file: prepares their samples, codes the color and alpha
 * images (or the images of a grid) with the intra-only AV1 encoder, and lays out the file's items,
 * properties and references: one master image per page, the first one primary, each with its
 * alpha, thumbnails and auxiliary images, an optional gain map, the two halves of a 16-bit image
 * and their sample transform item, and the Exif and XMP metadata.
 *
 * @implNote This implementation follows libavif's {@code avifEncoderAddImage} and
 * {@code avifEncoderFinish} ({@code src/write.c}, BSD-2): the quality to quantizer
 * mapping {@code ((100 - quality) * 63 + 50) / 100}, the property order of each item,
 * the {@code auxl}, {@code prem}, {@code dimg} and {@code cdsc} references, the bit depth
 * extension recipes of {@code avifEncoderCreateSatoImage} and the item layout of
 * {@code avifEncoderCreateBitDepthExtensionItems}, and the {@code a1lx} property of a layered image.
 */
public final class AvifStillEncoder {
    /**
     * The side of grid images for pictures larger than {@link #GRID_THRESHOLD}.
     */
    static final int AUTO_GRID_TILE = 4096;

    /**
     * The largest side coded as a single image when the options leave the grid automatic.
     */
    static final int GRID_THRESHOLD = 8192;

    /**
     * The alpha auxiliary type.
     */
    private static final String ALPHA = HeifProperty.AuxiliaryType.ALPHA_URN;

    /**
     * Prevents instantiation.
     */
    private AvifStillEncoder() {
        throw new AssertionError();
    }

    /**
     * One coded AV1 image: its OBUs and its codec configuration record.
     *
     * @param data the sequence header OBU and frame OBUs
     * @param av1C the codec configuration record
     * @param profile the AV1 profile
     * @param level the {@code seq_level_idx}
     * @param layerSizes the size of each spatial layer but the last of a layered image, or {@code null}
     */
    record Coded(byte[] data, byte[] av1C, int profile, int level, long[] layerSizes) {
        /**
         * Creates a single-layer image.
         *
         * @param data the sequence header OBU and frame OBU
         * @param av1C the codec configuration record
         * @param profile the AV1 profile
         * @param level the {@code seq_level_idx}
         */
        Coded(byte[] data, byte[] av1C, int profile, int level) {
            this(data, av1C, profile, level, null);
        }
    }

    /**
     * One master image of a file and what goes with it.
     *
     * @param picture the master picture
     * @param options its encoder settings and metadata
     * @param auxiliary its auxiliary images
     */
    public record Page(Picture picture, AvifEncoderOptions options, List<AvifAuxiliaryPicture> auxiliary) {
        /**
         * Copies the auxiliary images.
         */
        public Page {
            Objects.requireNonNull(picture, "picture");
            Objects.requireNonNull(options, "options");
            auxiliary = List.copyOf(auxiliary);
        }
    }

    /**
     * The coded images of one image item: one image, or the cells of a grid in raster order.
     *
     * @param width the image width
     * @param height the image height
     * @param depth the bit depth
     * @param channels the number of channels, 1 or 3
     * @param columns the grid columns, 0 for a single image
     * @param rows the grid rows, 0 for a single image
     * @param cellSize the side of the grid cells
     * @param cells the coded images
     */
    private record Image(int width, int height, int depth, int channels, int columns, int rows, int cellSize,
                         List<Coded> cells) {
    }

    /**
     * The coded images of one page.
     *
     * @param prepared the prepared picture
     * @param options the encoder settings
     * @param color the color image, the first input of the sample transform for a 16-bit picture
     * @param alpha the alpha image, or {@code null}
     * @param recipe the bit depth extension of a 16-bit picture, or {@code null}
     * @param extensionColor the second input of the sample transform, or {@code null}
     * @param extensionAlpha the alpha of the second input, or {@code null}
     * @param thumbnails the thumbnails, each a color image and an alpha image or {@code null}
     * @param thumbnailColor the color description of the thumbnails
     * @param auxiliary the auxiliary images
     */
    private record CodedPage(EncodeImage prepared, AvifEncoderOptions options, Image color, Image alpha,
                             AvifBitDepthExtension recipe, Image extensionColor, Image extensionAlpha,
                             List<Image[]> thumbnails, ColorInfo thumbnailColor, List<CodedAuxiliary> auxiliary) {
    }

    /**
     * A coded auxiliary image.
     *
     * @param type the auxiliary type
     * @param subtype the auxiliary subtype
     * @param image the coded image
     * @param color the color description of its samples
     */
    private record CodedAuxiliary(String type, byte[] subtype, Image image, ColorInfo color) {
    }

    /**
     * Returns the automatic tiling of an image: as many tiles of at least 512 by 512 samples as
     * fit, at most eight, split into more columns than rows for landscape images.
     *
     * @implNote This implementation follows libavif's {@code avifSetTileConfiguration} without
     * its cap by the thread count, so the coded image does not depend on the threads.
     * @param width the image width
     * @param height the image height
     * @return the base-2 logarithm of the tile columns in bits 8 and up, of the tile rows in the
     * low byte
     */
    static int tiling(int width, int height) {
        var minArea = 512L * 512;
        var tiles = Math.min(8, (int) (((long) width * height + minArea - 1) / minArea));
        var log2 = 31 - Integer.numberOfLeadingZeros(tiles);
        int cols;
        int rows;
        if (width >= height) {
            rows = log2 / 2;
            cols = log2 - rows;
        } else {
            cols = log2 / 2;
            rows = log2 - cols;
        }
        return cols << 8 | rows;
    }

    /**
     * Codes one prepared image as an AV1 key frame.
     *
     * @param image the prepared image, or one tile or the alpha image of it
     * @param quality the quality, 0 to 100
     * @param options the encoder settings
     * @param sequence whether the image is a frame of an image sequence, coded with a full
     * sequence header instead of the reduced still picture header
     * @return the coded image
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    static Coded code(EncodeImage image, int quality, AvifEncoderOptions options, boolean sequence)
            throws MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        return code(image, quality, options, sequence, null);
    }

    /**
     * Codes one prepared image as an AV1 key frame, keeping its reconstruction if asked.
     *
     * @param image the prepared image
     * @param quality the quality, 0 to 100
     * @param options the encoder settings
     * @param sequence whether the image is a frame of an image sequence
     * @param reconstruction receives a copy of the decoded luma, U and V planes, each with a stride of its width,
     * when not {@code null}
     * @return the coded image
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private static Coded code(EncodeImage image, int quality, AvifEncoderOptions options, boolean sequence,
                              short[][] reconstruction)
            throws MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var tiles = tiling(image.width(), image.height());
        var settings = StillSettings.of(DequantTables.qualityToQindex(quality), options.speed())
                .tiles(options.tileColumnsLog2().orElse(tiles >> 8), options.tileRowsLog2().orElse(tiles & 0xFF))
                .threads(options.threads()).reducedHeader(!sequence);
        try (var encoder = new StillFrameEncoder(image.width(), image.height(), SequenceHeader.layoutOf(image.format()),
                image.bitDepth(), image.color(), settings, options.limits())) {
            var strides = new int[]{image.width(), image.chromaWidth(), image.chromaWidth()};
            var data = encoder.encode(image.planes(), strides);
            if (reconstruction != null) {
                var recon = encoder.reconstruction();
                for (var plane = 0; plane < 3; plane++) {
                    if (image.planes()[plane] == null) {
                        continue;
                    }
                    var w = plane == 0 ? image.width() : image.chromaWidth();
                    var h = plane == 0 ? image.height() : image.chromaHeight();
                    var stride = recon.stride[plane == 0 ? 0 : 1];
                    var out = new short[w * h];
                    for (var y = 0; y < h; y++) {
                        System.arraycopy(recon.data[plane], y * stride, out, y * w, w);
                    }
                    reconstruction[plane] = out;
                }
            }
            var seq = encoder.sequenceHeader();
            return new Coded(data, encoder.codecConfigurationRecord(), seq.profile,
                    (seq.majorLevel[0] - 2) * 4 + seq.minorLevel[0]);
        }
    }

    /**
     * Codes one prepared image as a layered AV1 image: one temporal unit of {@link AvifEncoderOptions#layers()}
     * spatial layers, coded by the real-time encoder at the quantizer of the options' quality.
     *
     * @param image the prepared image
     * @param options the encoder settings
     * @return the coded image, with the size of each layer but the last
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private static Coded codeLayered(EncodeImage image, AvifEncoderOptions options)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        var quantizer = ((100 - options.quality()) * 63 + 50) / 100;
        var threads = options.threads() > 0 ? options.threads() : ParallelBands.THREADS;
        var settings = Av1EncoderOptions.forRealtime().toBuilder().spatialLayers(options.layers())
                .quantizers(quantizer, quantizer).dropFrames(false).noPeriodicKeyframes()
                .pictureFormat(image.format(), image.bitDepth()).color(image.color())
                .threads(Math.clamp(threads, 1, 64)).limits(options.limits()).build();
        try (var encoder = new Av1Encoder(image.width(), image.height(), settings)) {
            var packet = encoder.encodeFrame(new VideoFrame(toPicture(image), 0, 1, true)).orElseThrow(
                    () -> new IllegalStateException("the real-time encoder dropped the layered image"));
            var config = encoder.codecConfig().orElseThrow();
            var data = packet.data();
            var layerEnds = new long[options.layers()];
            var position = 0;
            var start = -1;
            while (position < data.length) {
                var header = data[position] & 0xFF;
                var type = (header >> 3) & 15;
                var extension = (header & 4) != 0;
                var spatialId = extension ? (data[position + 1] >> 3) & 3 : -1;
                var cursor = position + (extension ? 2 : 1);
                long size = 0;
                for (var i = 0; ; i++) {
                    var b = data[cursor++] & 0xFF;
                    size |= (long) (b & 0x7F) << (7 * i);
                    if ((b & 0x80) == 0) {
                        break;
                    }
                }
                var end = (int) (cursor + size);
                if (type == Obu.OBU_TD) {
                    position = end;
                    continue;
                }
                if (start < 0) {
                    start = position;
                }
                if (spatialId >= 0) {
                    layerEnds[spatialId] = end;
                }
                position = end;
            }
            var item = Arrays.copyOfRange(data, start, data.length);
            var sizes = new long[options.layers() - 1];
            var previous = (long) start;
            for (var s = 0; s < sizes.length; s++) {
                if (layerEnds[s] == 0) {
                    throw new IllegalStateException("the real-time encoder dropped spatial layer " + s);
                }
                sizes[s] = layerEnds[s] - previous;
                previous = layerEnds[s];
            }
            return new Coded(item, config, (config[1] & 0xFF) >> 5, config[1] & 0x1F, sizes);
        }
    }

    /**
     * Converts a prepared image to a planar picture of its depth.
     *
     * @param image the prepared image, without alpha
     * @return a {@link YuvPicture} at 8 bits, a {@link Yuv16Picture} otherwise
     */
    private static Picture toPicture(EncodeImage image) {
        var planes = image.planes();
        if (image.bitDepth() == 8) {
            var out = YuvPicture.allocate(image.width(), image.height(), image.format(), false, image.color());
            var targets = new byte[][]{out.y(), out.u(), out.v()};
            for (var plane = 0; plane < 3; plane++) {
                if (planes[plane] == null) {
                    continue;
                }
                for (var i = 0; i < planes[plane].length; i++) {
                    targets[plane][i] = (byte) planes[plane][i];
                }
            }
            return out;
        }
        var out = Yuv16Picture.allocate(image.width(), image.height(), image.format(), image.bitDepth(), false,
                image.color());
        var targets = new short[][]{out.y(), out.u(), out.v()};
        for (var plane = 0; plane < 3; plane++) {
            if (planes[plane] != null) {
                System.arraycopy(planes[plane], 0, targets[plane], 0, planes[plane].length);
            }
        }
        return out;
    }

    /**
     * Encodes a picture as an AVIF file.
     *
     * @param picture the picture, in any representation
     * @param options the encoder settings
     * @return the file
     */
    public static byte[] encode(Picture picture, AvifEncoderOptions options) throws MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        return encode(List.of(new Page(picture, options, List.of())), null, null);
    }

    /**
     * Encodes a picture as an AVIF file, with a gain map.
     *
     * @param picture the picture, in any representation
     * @param options the encoder settings of the picture
     * @param gainMap the gain map, or {@code null} for none
     * @param gainMapOptions the encoder settings of the gain map image, or {@code null} without a gain map
     * @return the file
     */
    public static byte[] encode(Picture picture, AvifEncoderOptions options, GainMap gainMap,
                                AvifEncoderOptions gainMapOptions) throws MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        return encode(List.of(new Page(picture, options, List.of())), gainMap, gainMapOptions);
    }

    /**
     * Encodes pages as an AVIF file on the module's helper threads, after checking each picture against the
     * limits of its options.
     *
     * @param pages the pages, at least one
     * @return the file
     * @throws MediaException.Unsupported if a picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds its limits, or
     * {@link #encode(List, GainMap, AvifEncoderOptions)} throws it
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encodePages(List<Page> pages)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        try (var _ = ParallelBands.operation()) {
            for (var page : pages) {
                LimitChecks.checkPictureLimits(page.options().limits(), page.picture().width(), page.picture().height());
            }
            return encode(pages, null, null);
        }
    }

    /**
     * Encodes pages as an AVIF file, the first one the primary image.
     *
     * <p>Each page is a master image: its color item, its alpha auxiliary item, its thumbnails and auxiliary
     * images, and the items of its metadata. A 16-bit page holds the two inputs of a sample transform item that an
     * alternatives group prefers to its color item. The gain map, if any, belongs to the first page: a hidden
     * {@code av01} item, monochrome for a gray gain map image and 4:4:4 with the identity matrix otherwise, both
     * full range, with the orientation of the color item, and a {@code tmap} item with the gain map metadata and
     * the {@code ispe} and alternate color properties, derived from the color item and the gain map item in that
     * order, preferred to the color item by an {@code altr} group; the file then gains the {@code tmap} brand. The
     * color item stays the primary item, so that readers without gain map or sample transform support show the
     * base image.
     *
     * @param pages the pages, at least one
     * @param gainMap the gain map of the first page, or {@code null} for none
     * @param gainMapOptions the encoder settings of the gain map image, or {@code null} without a gain map
     * @return the file
     * @throws MediaException.Unsupported if a picture's color description cannot be coded, or a 16-bit or layered
     * picture is given a gain map
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if a grid needs more than 256 images per side, a layered picture is wider
     * or taller than 8192 samples, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(List<Page> pages, GainMap gainMap, AvifEncoderOptions gainMapOptions)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        var coded = new ArrayList<CodedPage>(pages.size());
        for (var page : pages) {
            coded.add(codePage(page));
        }
        var first = coded.getFirst();
        if (gainMap != null && (first.recipe() != null || first.options().layers() > 1)) {
            throw new MediaException.Unsupported.Feature("avif", "a gain map with a 16-bit or layered picture");
        }
        if (pages.size() == 1 && gainMap == null) {
            var minimized = minimized(first, pages.getFirst().auxiliary());
            if (minimized != null) {
                return minimized;
            }
        }
        var all = new ArrayList<Coded>();
        for (var page : coded) {
            for (var image : new Image[]{page.color(), page.alpha(), page.extensionColor(), page.extensionAlpha()}) {
                if (image != null) {
                    all.addAll(image.cells());
                }
            }
            for (var thumbnail : page.thumbnails()) {
                for (var image : thumbnail) {
                    if (image != null) {
                        all.addAll(image.cells());
                    }
                }
            }
            for (var auxiliary : page.auxiliary()) {
                all.addAll(auxiliary.image().cells());
            }
        }
        var brands = brands(all, List.of());
        if (gainMap != null) {
            brands.add("tmap");
        }
        var writer = new HeifWriter("avif", "avif", brands);
        var primary = 0;
        for (var i = 0; i < coded.size(); i++) {
            var colorId = addPage(writer, coded.get(i), i == 0 ? gainMap : null, gainMapOptions);
            if (i == 0) {
                primary = colorId;
            }
        }
        writer.primary(primary);
        return writer.write();
    }

    /**
     * Codes the images of one page.
     *
     * @param page the page to code
     * @return the coded images
     */
    private static CodedPage codePage(Page page) throws MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var options = page.options();
        var image = EncodeImage.of("avif", page.picture(), options.chromaFormat().orElse(null),
                options.bitDepth().orElse(0), options.color(), options.isLossless(), options.premultipliedAlpha());
        var tileSize = options.gridTileSize().orElse(
                image.width() > GRID_THRESHOLD || image.height() > GRID_THRESHOLD ? AUTO_GRID_TILE : 0);
        if (options.layers() > 1 && tileSize > 0) {
            throw new MediaException.CapacityExceeded("avif: a layered image is at most " + GRID_THRESHOLD
                    + " samples wide and tall, not " + image.width() + "x" + image.height());
        }
        Image color;
        Image alpha = null;
        AvifBitDepthExtension recipe = null;
        Image extensionColor = null;
        Image extensionAlpha = null;
        if (image.bitDepth() == 16) {
            recipe = options.bitDepthExtension().orElse(options.isLossless() ? AvifBitDepthExtension.SPLIT_8_8
                    : AvifBitDepthExtension.OVERLAP_12_8);
            var halves = codeExtended(image, tileSize, recipe, options.quality(), options);
            color = halves[0];
            extensionColor = halves[1];
            if (image.alpha() != null) {
                var alphaHalves = codeExtended(image.alphaImage(), tileSize, recipe, options.alphaQuality(), options);
                alpha = alphaHalves[0];
                extensionAlpha = alphaHalves[1];
            }
        } else {
            color = codeImage(image, tileSize, options.quality(), options, options.layers() > 1);
            if (image.alpha() != null) {
                alpha = codeImage(image.alphaImage(), tileSize, options.alphaQuality(), options, false);
            }
        }
        var thumbnails = new ArrayList<Image[]>();
        ColorInfo thumbnailColor = null;
        var largest = Math.max(image.width(), image.height());
        for (var size : options.thumbnailSizes()) {
            if (size >= largest) {
                continue;
            }
            var width = Math.max(1, (int) Math.round((double) image.width() * size / largest));
            var height = Math.max(1, (int) Math.round((double) image.height() * size / largest));
            var scaled = ImageOps.resize(page.picture(), width, height, ResizeFilter.AREA);
            var depth = options.bitDepth().orElse(0) == 16 ? 12 : options.bitDepth().orElse(0);
            var thumbnail = EncodeImage.of("avif", scaled, options.chromaFormat().orElse(null), depth,
                    options.color(), options.isLossless(), options.premultipliedAlpha());
            thumbnailColor = thumbnail.color();
            var thumbnailAlpha = thumbnail.alpha() == null ? null
                    : codeImage(thumbnail.alphaImage(), 0, options.alphaQuality(), options, false);
            thumbnails.add(new Image[]{codeImage(thumbnail, 0, options.quality(), options, false), thumbnailAlpha});
        }
        var auxiliary = new ArrayList<CodedAuxiliary>();
        for (var picture : page.auxiliary()) {
            var gray = switch (picture.picture()) {
                case YuvPicture yuv -> yuv.chromaFormat() == ChromaFormat.MONOCHROME;
                case Yuv16Picture yuv -> yuv.chromaFormat() == ChromaFormat.MONOCHROME;
                case ChannelPicture channels -> channels.layout().colorModel() == ColorModel.GRAY;
                default -> false;
            };
            var depth = options.bitDepth().orElse(0) == 16 ? 12 : options.bitDepth().orElse(0);
            var prepared = EncodeImage.of("avif", picture.picture(),
                    gray ? ChromaFormat.MONOCHROME : options.chromaFormat().orElse(null), depth, options.color(),
                    options.isLossless(), false);
            var auxTile = options.gridTileSize().orElse(prepared.width() > GRID_THRESHOLD
                    || prepared.height() > GRID_THRESHOLD ? AUTO_GRID_TILE : 0);
            auxiliary.add(new CodedAuxiliary(picture.type(), picture.subtype(),
                    codeImage(prepared, auxTile, options.quality(), options, false), prepared.color()));
        }
        return new CodedPage(image, options, color, alpha, recipe, extensionColor, extensionAlpha, thumbnails,
                thumbnailColor, auxiliary);
    }

    /**
     * Returns the grid of an image size.
     *
     * @param width the image width
     * @param height the image height
     * @param tileSize the cell side, 0 for a single image
     * @return the columns and rows, 0 and 0 for a single image
     * @throws MediaException.CapacityExceeded if the grid has more than 256 cells per side
     */
    private static int[] grid(int width, int height, int tileSize) throws MediaException.CapacityExceeded {
        if (tileSize == 0) {
            return new int[]{0, 0};
        }
        var columns = (width + tileSize - 1) / tileSize;
        var rows = (height + tileSize - 1) / tileSize;
        if (columns > 256 || rows > 256) {
            throw new MediaException.CapacityExceeded("avif: an image grid holds at most 256 images per side, "
                    + "not " + columns + "x" + rows);
        }
        return new int[]{columns, rows};
    }

    /**
     * Codes an image, as one image or as the cells of a grid.
     *
     * @param image the prepared image
     * @param tileSize the side of the grid cells, 0 for a single image
     * @param quality the quality to code at
     * @param options the encoder settings
     * @param layered whether the single image is layered
     * @return the coded image
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws MediaException.CapacityExceeded if the output exceeds what the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private static Image codeImage(EncodeImage image, int tileSize, int quality, AvifEncoderOptions options,
                                   boolean layered)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        var grid = grid(image.width(), image.height(), tileSize);
        var cells = new ArrayList<Coded>();
        if (tileSize > 0) {
            for (var r = 0; r < grid[1]; r++) {
                for (var c = 0; c < grid[0]; c++) {
                    cells.add(code(image.tile(c * tileSize, r * tileSize, tileSize), quality, options, false));
                }
            }
        } else {
            cells.add(layered ? codeLayered(image, options) : code(image, quality, options, false));
        }
        var channels = image.format() == ChromaFormat.MONOCHROME ? 1 : 3;
        return new Image(image.width(), image.height(), image.bitDepth(), channels, grid[0], grid[1], tileSize, cells);
    }

    /**
     * Codes a 16-bit image as the two inputs of a sample transform.
     *
     * @param image the prepared 16-bit image, or its alpha image
     * @param tileSize the side of the grid cells, 0 for a single image
     * @param recipe how the samples are split
     * @param quality the quality of the lossy inputs
     * @param options the encoder settings
     * @return the first and the second input
     */
    private static Image[] codeExtended(EncodeImage image, int tileSize, AvifBitDepthExtension recipe, int quality,
                                        AvifEncoderOptions options) throws MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var grid = grid(image.width(), image.height(), tileSize);
        var firstCells = new ArrayList<Coded>();
        var secondCells = new ArrayList<Coded>();
        if (tileSize > 0) {
            for (var r = 0; r < grid[1]; r++) {
                for (var c = 0; c < grid[0]; c++) {
                    var pair = codeExtendedCell(image.tile(c * tileSize, r * tileSize, tileSize), recipe, quality,
                            options);
                    firstCells.add(pair[0]);
                    secondCells.add(pair[1]);
                }
            }
        } else {
            var pair = codeExtendedCell(image, recipe, quality, options);
            firstCells.add(pair[0]);
            secondCells.add(pair[1]);
        }
        var channels = image.format() == ChromaFormat.MONOCHROME ? 1 : 3;
        var firstDepth = recipe == AvifBitDepthExtension.SPLIT_8_8 ? 8 : 12;
        return new Image[]{
                new Image(image.width(), image.height(), firstDepth, channels, grid[0], grid[1], tileSize, firstCells),
                new Image(image.width(), image.height(), 8, channels, grid[0], grid[1], tileSize, secondCells)};
    }

    /**
     * Splits one 16-bit image or grid cell as a recipe describes and codes both halves.
     *
     * @param image the 16-bit image
     * @param recipe how the samples are split
     * @param quality the quality of the lossy halves
     * @param options the encoder settings
     * @return the first and the second input
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private static Coded[] codeExtendedCell(EncodeImage image, AvifBitDepthExtension recipe, int quality,
                                            AvifEncoderOptions options)
            throws MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var planes = image.planes();
        var firstPlanes = new short[3][];
        var firstDepth = recipe == AvifBitDepthExtension.SPLIT_8_8 ? 8 : 12;
        var shift = 16 - firstDepth;
        for (var plane = 0; plane < 3; plane++) {
            if (planes[plane] == null) {
                continue;
            }
            var out = new short[planes[plane].length];
            for (var i = 0; i < out.length; i++) {
                out[i] = (short) ((planes[plane][i] & 0xFFFF) >>> shift);
            }
            firstPlanes[plane] = out;
        }
        var first = new EncodeImage(image.width(), image.height(), image.format(), firstDepth, image.color(),
                firstPlanes, null);
        // the most significant bits are lossless unless the second image overlaps them (libavif)
        var overlap = recipe == AvifBitDepthExtension.OVERLAP_12_8;
        var reconstruction = overlap ? new short[3][] : null;
        var firstCoded = code(first, overlap ? quality : 100, options, false, reconstruction);
        var secondPlanes = new short[3][];
        for (var plane = 0; plane < 3; plane++) {
            if (planes[plane] == null) {
                continue;
            }
            var out = new short[planes[plane].length];
            for (var i = 0; i < out.length; i++) {
                var v = planes[plane][i] & 0xFFFF;
                out[i] = (short) switch (recipe) {
                    case SPLIT_8_8 -> v & 0xFF;
                    // scaled to 8 bits, offset to round the truncating division after a lossy coding
                    case SPLIT_12_4 -> (v & 15) * 16 + (quality == 100 ? 0 : 7);
                    case OVERLAP_12_8 -> Math.clamp(v - reconstruction[plane][i] * 16L + 128, 0, 255);
                };
            }
            secondPlanes[plane] = out;
        }
        var second = new EncodeImage(image.width(), image.height(), image.format(), 8, image.color(), secondPlanes,
                null);
        return new Coded[]{firstCoded, code(second, quality, options, false)};
    }

    /**
     * Returns the sample transform of a recipe ({@code avifSampleTransformRecipeToExpression}), on 32-bit
     * intermediate values.
     *
     * @param recipe the bit depth extension recipe
     * @return the transform of two inputs
     */
    static HeifSampleTransform sampleTransform(AvifBitDepthExtension recipe) {
        final var input1 = 1;
        final var input2 = 2;
        final var constant = 0;
        final var sum = 128;
        final var difference = 129;
        final var product = 130;
        final var quotient = 131;
        final var or = 133;
        return switch (recipe) {
            case SPLIT_8_8 -> new HeifSampleTransform(32, new int[]{constant, input1, product, input2, or},
                    new long[]{256, 0, 0, 0, 0}, 2);
            case SPLIT_12_4 -> new HeifSampleTransform(32,
                    new int[]{constant, input1, product, input2, constant, quotient, sum},
                    new long[]{16, 0, 0, 0, 16, 0, 0}, 2);
            case OVERLAP_12_8 -> new HeifSampleTransform(32,
                    new int[]{constant, input1, product, input2, sum, constant, difference},
                    new long[]{16, 0, 0, 0, 0, 128, 0}, 2);
        };
    }

    /**
     * Adds the items of a coded image: the item of a single image, or the hidden cells and the grid item.
     *
     * @param writer the file
     * @param image the coded image
     * @param hidden whether the image item is hidden
     * @param properties the properties after the extent and pixel information (and, for a single image, the codec
     * configuration and the layer sizes)
     * @return the image item
     */
    private static int addImage(HeifWriter writer, Image image, boolean hidden, List<HeifWriter.Property> properties)
            throws MediaException.CapacityExceeded {
        var ispe = HeifWriter.ispe(image.width(), image.height());
        var pixi = HeifWriter.pixi(image.depth(), image.channels());
        if (image.columns() == 0) {
            var coded = image.cells().getFirst();
            var props = new ArrayList<HeifWriter.Property>();
            props.add(ispe);
            props.add(pixi);
            props.add(av1C(coded.av1C()));
            props.addAll(properties);
            if (coded.layerSizes() != null) {
                props.add(HeifWriter.a1lx(coded.layerSizes()));
            }
            return writer.addItem("av01", coded.data(), hidden, props.toArray(HeifWriter.Property[]::new));
        }
        var cellIds = new int[image.cells().size()];
        var cellExtent = HeifWriter.ispe(image.cellSize(), image.cellSize());
        for (var i = 0; i < cellIds.length; i++) {
            var coded = image.cells().get(i);
            cellIds[i] = writer.addItem("av01", coded.data(), true, av1C(coded.av1C()), cellExtent, pixi);
        }
        var props = new ArrayList<HeifWriter.Property>();
        props.add(ispe);
        props.add(pixi);
        props.addAll(properties);
        var gridId = writer.addIdatItem("grid", HeifWriter.grid(image.rows(), image.columns(), image.width(),
                image.height()), hidden, props.toArray(HeifWriter.Property[]::new));
        writer.reference("dimg", gridId, cellIds);
        return gridId;
    }

    /**
     * Adds the items of a page and returns its color item.
     *
     * @param writer the file
     * @param page the coded page
     * @param gainMap the gain map of the page, or {@code null}
     * @param gainMapOptions the encoder settings of the gain map image, or {@code null}
     * @return the color item
     */
    private static int addPage(HeifWriter writer, CodedPage page, GainMap gainMap,
                               AvifEncoderOptions gainMapOptions) throws MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var options = page.options();
        var image = page.prepared();
        var orientation = HeifWriter.orientation(options.orientation());
        var colorProps = new ArrayList<>(colorProperties(image.color(), options));
        colorProps.addAll(orientation);
        var colorId = addImage(writer, page.color(), false, colorProps);
        var alphaId = 0;
        if (page.alpha() != null) {
            alphaId = addImage(writer, page.alpha(), false, List.of(HeifWriter.auxC(ALPHA)));
        }
        if (page.recipe() != null) {
            var transform = sampleTransform(page.recipe());
            var satoId = writer.addIdatItem("sato", transform.toByteArray(),
                    HeifWriter.ispe(image.width(), image.height()),
                    HeifWriter.pixi(16, page.color().channels()));
            writer.alternatives(satoId, colorId);
            var extensionId = addImage(writer, page.extensionColor(), true, List.of());
            writer.reference("dimg", satoId, colorId, extensionId);
            if (page.extensionAlpha() != null) {
                var extensionAlphaId = addImage(writer, page.extensionAlpha(), false,
                        List.of(HeifWriter.auxC(ALPHA)));
                writer.reference("auxl", extensionAlphaId, extensionId);
                if (options.premultipliedAlpha()) {
                    writer.reference("prem", extensionId, extensionAlphaId);
                }
            }
        }
        for (var thumbnail : page.thumbnails()) {
            var props = new ArrayList<>(colorProperties(page.thumbnailColor(), options));
            props.addAll(orientation);
            var thumbnailId = addImage(writer, thumbnail[0], false, props);
            writer.reference("thmb", thumbnailId, colorId);
            if (thumbnail[1] != null) {
                var thumbnailAlphaId = addImage(writer, thumbnail[1], false, List.of(HeifWriter.auxC(ALPHA)));
                writer.reference("auxl", thumbnailAlphaId, thumbnailId);
                if (options.premultipliedAlpha()) {
                    writer.reference("prem", thumbnailId, thumbnailAlphaId);
                }
            }
        }
        for (var auxiliary : page.auxiliary()) {
            var props = new ArrayList<HeifWriter.Property>();
            var color = auxiliary.color();
            props.add(HeifWriter.nclx(color.primaries().code(), color.transfer().code(), color.matrix().code(),
                    color.range() == ColorRange.FULL));
            props.add(HeifWriter.auxC(auxiliary.type(), auxiliary.subtype()));
            props.addAll(orientation);
            var auxiliaryId = addImage(writer, auxiliary.image(), false, props);
            writer.reference("auxl", auxiliaryId, colorId);
        }
        if (gainMap != null) {
            addGainMap(writer, colorId, image.width(), image.height(), options, gainMap, gainMapOptions);
        }
        if (alphaId != 0) {
            writer.reference("auxl", alphaId, colorId);
            if (options.premultipliedAlpha()) {
                writer.reference("prem", colorId, alphaId);
            }
        }
        writer.addMetadata(colorId, options.exif().orElse(null), options.xmp().orElse(null));
        return colorId;
    }

    /**
     * Writes a page in the low-overhead format, when its options ask for it and the {@code mini} box can describe
     * it.
     *
     * @param page the coded page
     * @param auxiliary the auxiliary images of the page
     * @return the file, or {@code null} for a regular one
     */
    private static byte[] minimized(CodedPage page, List<AvifAuxiliaryPicture> auxiliary) {
        var options = page.options();
        if (!options.lowOverhead() || page.recipe() != null || page.color().columns() != 0
                || !page.thumbnails().isEmpty() || !auxiliary.isEmpty()) {
            return null;
        }
        var image = page.prepared();
        var color = page.color().cells().getFirst();
        var alpha = page.alpha() == null ? null : page.alpha().cells().getFirst();
        var content = new MinimizedImageWriter.Content("av01", "av1C", "avif", image.width(), image.height(),
                image.format(), image.bitDepth(), image.color(),
                options.colorProfile().map(ColorProfile::toByteArray).orElse(null), options.orientation(),
                color.av1C(), color.data(), alpha == null ? null : alpha.av1C(), alpha == null ? null : alpha.data(),
                options.premultipliedAlpha(), options.exif().orElse(null), options.xmp().orElse(null));
        return MinimizedImageWriter.write(content).orElse(null);
    }

    /**
     * Adds the gain map item, the {@code tmap} item that derives the alternate rendition, and their
     * {@code altr} group.
     *
     * @param writer the file
     * @param colorId the color item
     * @param width the width of the color image
     * @param height the height of the color image
     * @param options the encoder settings of the picture
     * @param gainMap the gain map
     * @param gainMapOptions the encoder settings of the gain map image
     */
    private static void addGainMap(HeifWriter writer, int colorId, int width, int height, AvifEncoderOptions options,
                                   GainMap gainMap, AvifEncoderOptions gainMapOptions)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        var picture = gainMap.image();
        var gray = switch (picture) {
            case YuvPicture yuv -> yuv.chromaFormat() == ChromaFormat.MONOCHROME;
            case Yuv16Picture yuv -> yuv.chromaFormat() == ChromaFormat.MONOCHROME;
            case ChannelPicture channels -> channels.layout().colorModel() == ColorModel.GRAY;
            default -> false;
        };
        var color = new ColorInfo(gray ? MatrixCoefficients.BT601 : MatrixCoefficients.IDENTITY, ColorRange.FULL,
                ColorPrimaries.UNSPECIFIED, TransferCharacteristics.UNSPECIFIED);
        var image = EncodeImage.of("avif", picture, gray ? ChromaFormat.MONOCHROME : ChromaFormat.YUV444,
                gainMapOptions.bitDepth().orElse(0), color, gainMapOptions.isLossless(), false);
        var coded = code(image, gainMapOptions.quality(), gainMapOptions, false);
        var signaled = image.color();
        var gainMapProps = new ArrayList<HeifWriter.Property>();
        gainMapProps.add(HeifWriter.ispe(image.width(), image.height()));
        gainMapProps.add(HeifWriter.pixi(image.bitDepth(), gray ? 1 : 3));
        gainMapProps.add(av1C(coded.av1C()));
        gainMapProps.add(HeifWriter.nclx(signaled.primaries().code(), signaled.transfer().code(),
                signaled.matrix().code(), signaled.range() == ColorRange.FULL));
        // the orientation goes on both inputs of the tmap item and not on the tmap item itself, the layout
        // libavif writes and the only one it accepts
        gainMapProps.addAll(HeifWriter.orientation(options.orientation()));
        var gainMapId = writer.addItem("av01", coded.data(), true, gainMapProps.toArray(HeifWriter.Property[]::new));
        var properties = new ArrayList<HeifWriter.Property>();
        properties.add(HeifWriter.ispe(width, height));
        gainMap.alternateProfile().ifPresent(profile -> {
            var info = profile.colorInfo();
            if (info.isPresent()) {
                var cicp = info.get();
                properties.add(HeifWriter.nclx(cicp.primaries().code(), cicp.transfer().code(), cicp.matrix().code(),
                        cicp.range() == ColorRange.FULL));
            } else {
                properties.add(HeifWriter.icc(profile.toByteArray()));
            }
        });
        gainMap.alternateLightLevel().ifPresent(level -> properties.add(HeifWriter.clli(
                level.maxContentLightLevel(), level.maxFrameAverageLightLevel())));
        var metadata = gainMap.metadata().toByteArray();
        var payload = new byte[metadata.length + 1];
        System.arraycopy(metadata, 0, payload, 1, metadata.length);
        var toneMapId = writer.addIdatItem("tmap", payload, properties.toArray(HeifWriter.Property[]::new));
        writer.reference("dimg", toneMapId, colorId, gainMapId);
        writer.alternatives(toneMapId, colorId);
    }

    /**
     * Returns the compatible brands of a file: the AVIF and MIAF brands and the AVIF profile
     * brand the coded images conform to, if any.
     *
     * @param color the coded color images
     * @param alpha the coded alpha images
     * @return the brands
     */
    static List<String> brands(List<Coded> color, List<Coded> alpha) {
        var brands = new ArrayList<>(List.of("avif", "mif1", "miaf"));
        var baseline = true;
        var advanced = true;
        for (var list : List.of(color, alpha)) {
            for (var coded : list) {
                baseline &= coded.profile() == 0 && coded.level() <= 13;
                advanced &= coded.profile() <= 1 && coded.level() <= 16;
            }
        }
        if (baseline) {
            brands.add("MA1B");
        } else if (advanced) {
            brands.add("MA1A");
        }
        return brands;
    }

    /**
     * Returns an AV1 codec configuration property.
     *
     * @param record the {@code av1C} record
     * @return the property, essential
     */
    static HeifWriter.Property av1C(byte[] record) {
        return HeifWriter.configuration("av1C", record);
    }

    /**
     * Returns the color properties of the color item: the {@code nclx} description, the ICC
     * profile, and the high dynamic range metadata.
     *
     * @param color the color description of the samples
     * @param options the encoder settings, whose ICC profile is added
     * @return the properties
     */
    static List<HeifWriter.Property> colorProperties(ColorInfo color, AvifEncoderOptions options) {
        return HeifWriter.colorProperties(color, options.colorProfile().orElse(null));
    }
}

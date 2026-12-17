package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorModel;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.heic.HeicAuxiliaryPicture;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.color.YcgcoR;
import com.github.auties00.smalt.internal.heif.EncodeImage;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.heif.HeifWriter;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.video.VideoFrame;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Encodes a still picture as a HEIC file: prepares its samples, codes the color and alpha images (or the images
 * of a grid), its thumbnails, auxiliary images and gain map with the HEVC or AVC encoder of the options, and lays out
 * the file's items, properties, references and groups with {@link HeifWriter}.
 *
 * <p>Lossy images are 4:2:0 unless the options set a chroma format; lossless images keep the chroma format of a
 * planar picture and code RGB as 4:4:4 with the identity matrix. An image of odd width or height whose chroma format
 * halves that dimension is coded one sample wider or taller, the last column or row repeated, and an essential clean
 * aperture ({@code clap}) property crops it back; the tiles of a grid are even, and the grid's output size crops
 * their canvas instead. The alpha image is a picture of the color image's chroma format whose luma holds the alpha
 * samples, with neutral chroma and full-range samples, whose {@code auxC} property names the HEVC alpha type
 * {@code urn:mpeg:hevc:2015:auxid:1}.
 *
 * <p>A thumbnail is the picture scaled down and coded like it as one image, referencing the color item with
 * {@code thmb}. An auxiliary picture is coded as an image of its own, monochrome when it is gray, with its type in an
 * {@code auxC} property and an {@code auxl} reference to the color item. A gain map (ISO 21496-1) is coded as a
 * hidden image, monochrome when it is gray and 4:4:4 with the identity matrix otherwise, which a tone map derived
 * image item ({@code tmap}, ISO/IEC 23008-12 6.6.2.4) combines with the color item; an alternatives entity group
 * ({@code altr}) prefers the tone map item to the color item, so that readers without gain map support show the
 * picture.
 */
public final class HeicStillEncoder {
    /**
     * The side of grid images for pictures larger than HEVC level 5.1 allows.
     */
    static final int AUTO_GRID_TILE = 512;

    /**
     * The largest picture HEVC level 5.1 allows, in luma samples ({@code MaxLumaPs}).
     */
    static final long LEVEL_5_1_PICTURE = 8_912_896L;

    /**
     * The longest side HEVC level 5.1 allows, {@code sqrt(8 * MaxLumaPs)}.
     */
    static final int LEVEL_5_1_SIDE = 8444;

    /**
     * Prevents instantiation.
     */
    private HeicStillEncoder() {
        throw new AssertionError();
    }

    /**
     * One coded picture.
     *
     * @param data the length-prefixed NAL units of the picture
     * @param config the decoder configuration record of the picture ({@code hvcC} or {@code avcC})
     * @param width the reconstructed width, even where the chroma format halves the width
     * @param height the reconstructed height, even where the chroma format halves the height
     */
    record Coded(byte[] data, byte[] config, int width, int height) {
    }

    /**
     * One coded image: a single coded picture, or the pictures of an image grid.
     *
     * @param width the displayed width
     * @param height the displayed height
     * @param depth the bit depth
     * @param format the chroma format
     * @param columns the grid images per row, 0 for a single picture
     * @param rows the grid images per column, 0 for a single picture
     * @param cells the coded pictures, in raster order
     */
    record Image(int width, int height, int depth, ChromaFormat format, int columns, int rows, List<Coded> cells) {
        /**
         * {@return the channels the pixel information property declares: 1 for monochrome, else 3}
         */
        int channels() {
            return format == ChromaFormat.MONOCHROME ? 1 : 3;
        }
    }

    /**
     * Returns the HEVC or AVC quantizer of a quality.
     *
     * @param quality the quality, from 0 to 100
     * @return the quantizer, from 0 to 51
     */
    static int quantizer(int quality) {
        return ((100 - quality) * 51 + 50) / 100;
    }

    /**
     * Returns the coded bit depth of a picture.
     *
     * @param picture the picture to code, in any representation
     * @param options the encoder settings
     * @return 8, 10 or 12
     */
    static int bitDepth(Picture picture, HeicEncoderOptions options) {
        if (options.bitDepth().isPresent()) {
            return options.bitDepth().getAsInt();
        }
        return switch (picture) {
            case RgbaPicture _, YuvPicture _ -> 8;
            case Rgba16Picture _ -> 10;
            case Yuv16Picture yuv -> yuv.bitDepth() <= 8 ? 8 : 10;
            case ChannelPicture channels -> channels.bitDepth() <= 8 ? 8 : 10;
        };
    }

    /**
     * Prepares a picture at the coded depth: in the options' chroma format, or else 4:2:0 for lossy coding and, for
     * lossless coding, the chroma format of a planar picture (monochrome becoming 4:2:0) and 4:4:4 RGB with the
     * identity matrix; RGB is converted with the options' color description.
     *
     * @param picture the picture to code, in any representation
     * @param options the encoder settings
     * @return the prepared image
     * @throws MediaException.Unsupported if the picture's color description cannot be coded: a YCgCo-R matrix, or
     * the identity matrix on an image that is not 4:4:4 or, with automatic chroma, not lossless
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted
     */
    static EncodeImage prepare(Picture picture, HeicEncoderOptions options) throws MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var lossless = options.lossless();
        var format = options.chromaFormat().orElse(null);
        if (format == null) {
            format = ChromaFormat.YUV420;
            if (lossless) {
                format = switch (picture) {
                    case YuvPicture yuv when yuv.chromaFormat() == ChromaFormat.MONOCHROME -> ChromaFormat.YUV420;
                    case Yuv16Picture yuv when yuv.chromaFormat() == ChromaFormat.MONOCHROME -> ChromaFormat.YUV420;
                    default -> null;
                };
            }
        }
        var image = EncodeImage.of("heic", picture, format, bitDepth(picture, options), options.color(), lossless,
                options.premultipliedAlpha());
        var matrix = image.color().matrix();
        if (YcgcoR.applies(matrix)) {
            throw new MediaException.Unsupported.Feature("heic", "the HEIC encoder does not code the " + matrix
                    + " matrix");
        }
        if (matrix == MatrixCoefficients.IDENTITY && (image.format() != ChromaFormat.YUV444
                || !lossless && options.chromaFormat().isEmpty())) {
            throw new MediaException.Unsupported.Feature("heic", "the identity matrix needs 4:4:4 coding");
        }
        return image;
    }

    /**
     * Returns the color description an alpha image signals: full range, everything else unspecified.
     *
     * @return the description
     */
    static ColorInfo alphaColor() {
        return new ColorInfo(MatrixCoefficients.UNSPECIFIED, ColorRange.FULL, ColorPrimaries.UNSPECIFIED,
                TransferCharacteristics.UNSPECIFIED);
    }

    /**
     * Returns the picture of a prepared image, or the picture of its alpha plane with neutral chroma in the
     * image's chroma format, so that both reconstruct to the same size.
     *
     * @param image the prepared image
     * @param alpha whether to return the alpha plane's picture
     * @return the picture, at the image's depth
     */
    static Yuv16Picture picture(EncodeImage image, boolean alpha) {
        var builder = Yuv16Picture.builder().size(image.width(), image.height()).chromaFormat(image.format())
                .bitDepth(image.bitDepth());
        var cw = image.chromaWidth();
        if (alpha) {
            builder.color(alphaColor()).luma(image.alpha(), image.width());
            if (image.format().hasChroma()) {
                var neutral = new short[cw * image.chromaHeight()];
                Arrays.fill(neutral, (short) (1 << (image.bitDepth() - 1)));
                builder.chroma(neutral, neutral, cw);
            }
            return builder.build();
        }
        builder.color(image.color()).luma(image.planes()[0], image.width());
        if (image.format().hasChroma()) {
            builder.chroma(image.planes()[1], image.planes()[2], cw);
        }
        return builder.build();
    }

    /**
     * Returns the size an encoder of a chroma format reconstructs: a dimension the format halves rounded up to an
     * even number.
     *
     * @param size the picture width or height
     * @param shift the format's subsampling shift of that dimension
     * @return the reconstructed size
     */
    static int codedSize(int size, int shift) {
        return (size + (1 << shift) - 1) & -(1 << shift);
    }

    /**
     * Codes one picture as a still image.
     *
     * @param picture the picture, at the coded depth and chroma format
     * @param quality the quality, from 0 to 100
     * @param threads the encoder threads, from 1 to 64
     * @param options the encoder settings, whose codec, losslessness, speed and limits apply
     * @return the coded picture
     */
    static Coded code(Yuv16Picture picture, int quality, int threads, HeicEncoderOptions options)
            throws MediaException.LimitExceeded, InterruptedException {
        var format = picture.chromaFormat();
        try (var encoder = HeicCoding.still(picture.width(), picture.height(), picture.bitDepth(), format, quality,
                picture.color(), threads, options)) {
            encoder.encode(new VideoFrame(picture, 0, 1, true));
            encoder.finish();
            return new Coded(encoder.poll().data(), encoder.codecConfig().orElseThrow(),
                    codedSize(picture.width(), format.shiftX()), codedSize(picture.height(), format.shiftY()));
        } catch (MediaException.Unsupported | MediaException.CapacityExceeded exception) {
            throw new AssertionError("the picture has the encoder's own format, and hevc and avc hold every picture of "
                    + "their levels", exception);
        }
    }

    /**
     * Returns the image grid of a picture.
     *
     * @param width the picture width
     * @param height the picture height
     * @param options the encoder settings
     * @return the side of the grid images, or 0 for a single image
     */
    static int gridTile(int width, int height, HeicEncoderOptions options) {
        if (options.gridTileSize().isPresent()) {
            return options.gridTileSize().getAsInt();
        }
        var large = (long) width * height > LEVEL_5_1_PICTURE || width > LEVEL_5_1_SIDE || height > LEVEL_5_1_SIDE;
        return large ? AUTO_GRID_TILE : 0;
    }

    /**
     * Checks that a file can hold the image grids of a picture: at most 256 images per side, and few enough
     * images for the file's items, counting the grid items and the Exif and XMP items.
     *
     * @param cols the images per row
     * @param rows the images per column
     * @param alpha whether the picture has an alpha grid besides its color grid
     * @throws MediaException.CapacityExceeded if the grid does not fit
     */
    static void checkGrid(int cols, int rows, boolean alpha) throws MediaException.CapacityExceeded {
        if (cols > 256 || rows > 256) {
            throw new MediaException.CapacityExceeded("heic: an image grid holds at most 256 images per side, "
                    + "not " + cols + "x" + rows);
        }
        var grids = alpha ? 2 : 1;
        if ((long) cols * rows * grids + grids + 2 > HeifWriter.MAX_ITEMS) {
            throw new MediaException.CapacityExceeded("heic: a file holds at most " + HeifWriter.MAX_ITEMS
                    + " items, too few for " + grids + " grids of " + cols + "x" + rows + " images");
        }
    }

    /**
     * Returns the threads of the shared pool one picture may use.
     *
     * @param options the encoder settings
     * @return the thread count, from 1 to 64
     */
    static int threads(HeicEncoderOptions options) {
        return Math.clamp(options.threads() == 0 ? ParallelBands.THREADS : options.threads(), 1, 64);
    }

    /**
     * Codes the color or alpha plane of a prepared image, as a grid of separately coded images when the image is
     * split into tiles.
     *
     * @param image the prepared image
     * @param alpha whether to code the alpha plane rather than the color
     * @param tileSize the side of the grid images, or 0 for a single image
     * @param quality the quality, from 0 to 100
     * @param options the encoder settings
     * @return the coded image
     */
    private static Image codeImage(EncodeImage image, boolean alpha, int tileSize, int quality,
                                   HeicEncoderOptions options)
            throws MediaException.LimitExceeded, InterruptedException {
        var threads = threads(options);
        if (tileSize == 0) {
            return new Image(image.width(), image.height(), image.bitDepth(), image.format(), 0, 0,
                    List.of(code(picture(image, alpha), quality, threads, options)));
        }
        var columns = (image.width() + tileSize - 1) / tileSize;
        var rows = (image.height() + tileSize - 1) / tileSize;
        var count = columns * rows;
        var tiles = new Coded[count];
        var bands = Math.min(threads, count);
        ParallelBands.<MediaException.LimitExceeded>runInterruptibly(bands, band -> {
            for (var i = ParallelBands.start(band, bands, count); i < ParallelBands.start(band + 1, bands, count);
                 i++) {
                var tile = image.tile(i % columns * tileSize, i / columns * tileSize, tileSize);
                tiles[i] = code(picture(tile, alpha), quality, 1, options);
            }
        });
        return new Image(image.width(), image.height(), image.bitDepth(), image.format(), columns, rows,
                List.of(tiles));
    }

    /**
     * Encodes a picture as a HEIC file.
     *
     * @param picture the picture, in any representation
     * @param options the encoder settings
     * @return the file
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the grid needs more than 256 images per side, the file would hold more
     * than {@value HeifWriter#MAX_ITEMS} items, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, HeicEncoderOptions options) throws MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        return encode(picture, options, List.of(), null, null);
    }

    /**
     * Encodes a picture with its auxiliary images and gain map as a HEIC file.
     *
     * @param picture the picture, in any representation
     * @param options the encoder settings of the picture, its thumbnails and auxiliary images
     * @param auxiliary the auxiliary images, in item order
     * @param gainMap the gain map, or {@code null}
     * @param gainMapOptions the encoder settings of the gain map image, whose codec is replaced by that of
     * {@code options}; ignored without a gain map
     * @return the file
     * @throws IllegalArgumentException if a gain map metadata value is too large for a 32-bit fraction
     * @throws MediaException.Unsupported if a picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the grid needs more than 256 images per side, the file would hold more
     * than {@value HeifWriter#MAX_ITEMS} items, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, HeicEncoderOptions options, List<HeicAuxiliaryPicture> auxiliary,
                                GainMap gainMap, HeicEncoderOptions gainMapOptions)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        var image = prepare(picture, options);
        var tileSize = gridTile(image.width(), image.height(), options);
        if (tileSize > 0) {
            checkGrid((image.width() + tileSize - 1) / tileSize, (image.height() + tileSize - 1) / tileSize,
                    image.alpha() != null);
        }
        var color = codeImage(image, false, tileSize, options.quality(), options);
        var alpha = image.alpha() == null ? null : codeImage(image, true, tileSize, options.alphaQuality(), options);
        var coded = new ArrayList<Image>();
        coded.add(color);
        var thumbnails = new ArrayList<Image[]>();
        var thumbnailColors = new ArrayList<ColorInfo>();
        var largest = Math.max(image.width(), image.height());
        for (var size : options.thumbnailSizes()) {
            if (size >= largest) {
                continue;
            }
            var width = Math.max(1, (int) Math.round((double) image.width() * size / largest));
            var height = Math.max(1, (int) Math.round((double) image.height() * size / largest));
            var thumbnail = prepare(ImageOps.resize(picture, width, height, ResizeFilter.AREA), options);
            var thumbnailAlpha = thumbnail.alpha() == null ? null
                    : codeImage(thumbnail, true, 0, options.alphaQuality(), options);
            thumbnails.add(new Image[]{codeImage(thumbnail, false, 0, options.quality(), options), thumbnailAlpha});
            thumbnailColors.add(thumbnail.color());
            coded.add(thumbnails.getLast()[0]);
        }
        var auxiliaryImages = new ArrayList<Image>();
        var auxiliaryColors = new ArrayList<ColorInfo>();
        for (var entry : auxiliary) {
            var prepared = EncodeImage.of("heic", entry.picture(), gray(entry.picture()) ? ChromaFormat.MONOCHROME
                            : options.chromaFormat().orElse(options.lossless() ? null : ChromaFormat.YUV420),
                    bitDepth(entry.picture(), options), options.color(), options.lossless(), false);
            auxiliaryImages.add(codeImage(prepared, false, gridTile(prepared.width(), prepared.height(), options),
                    options.quality(), options));
            auxiliaryColors.add(prepared.color());
            coded.add(auxiliaryImages.getLast());
        }
        Image gainMapImage = null;
        ColorInfo gainMapColor = null;
        if (gainMap != null) {
            var gainOptions = gainMapOptions.toBuilder().codec(options.codec()).build();
            var gainPicture = gainMap.image();
            var gray = gray(gainPicture);
            var gainColor = new ColorInfo(gray ? MatrixCoefficients.BT601 : MatrixCoefficients.IDENTITY,
                    ColorRange.FULL, ColorPrimaries.UNSPECIFIED, TransferCharacteristics.UNSPECIFIED);
            var prepared = EncodeImage.of("heic", gainPicture, gray ? ChromaFormat.MONOCHROME : ChromaFormat.YUV444,
                    bitDepth(gainPicture, gainOptions), gainColor, gainOptions.lossless(), false);
            gainMapImage = codeImage(prepared, false, gridTile(prepared.width(), prepared.height(), gainOptions),
                    gainOptions.quality(), gainOptions);
            gainMapColor = prepared.color();
            coded.add(gainMapImage);
        }
        var codec = options.codec();
        var extended = false;
        for (var each : coded) {
            extended |= HeicCoding.extended(each.depth(), each.format());
        }
        var brands = HeicCoding.stillBrands(codec, extended);
        if (gainMap != null) {
            brands.add("tmap");
        }
        var writer = new HeifWriter("heic", HeicCoding.imageBrand(codec, extended), brands);
        var orientation = HeifWriter.orientation(options.orientation());
        var colorProps = new ArrayList<HeifWriter.Property>();
        colorProps.addAll(HeifWriter.colorProperties(image.color(), options.colorProfile().orElse(null)));
        colorProps.addAll(orientation);
        var colorId = addImage(writer, codec, color, false, colorProps);
        var alphaId = 0;
        if (alpha != null) {
            alphaId = addImage(writer, codec, alpha, false,
                    List.of(HeifWriter.auxC(HeifProperty.AuxiliaryType.HEVC_ALPHA_URN)));
        }
        writer.primary(colorId);
        for (var i = 0; i < thumbnails.size(); i++) {
            var props = new ArrayList<>(HeifWriter.colorProperties(thumbnailColors.get(i),
                    options.colorProfile().orElse(null)));
            props.addAll(orientation);
            var thumbnailId = addImage(writer, codec, thumbnails.get(i)[0], false, props);
            writer.reference("thmb", thumbnailId, colorId);
            if (thumbnails.get(i)[1] != null) {
                var thumbnailAlphaId = addImage(writer, codec, thumbnails.get(i)[1], false,
                        List.of(HeifWriter.auxC(HeifProperty.AuxiliaryType.HEVC_ALPHA_URN)));
                writer.reference("auxl", thumbnailAlphaId, thumbnailId);
                if (options.premultipliedAlpha()) {
                    writer.reference("prem", thumbnailId, thumbnailAlphaId);
                }
            }
        }
        for (var i = 0; i < auxiliaryImages.size(); i++) {
            var props = new ArrayList<HeifWriter.Property>();
            props.add(nclx(auxiliaryColors.get(i)));
            props.add(HeifWriter.auxC(auxiliary.get(i).type(), auxiliary.get(i).subtype()));
            props.addAll(orientation);
            writer.reference("auxl", addImage(writer, codec, auxiliaryImages.get(i), false, props), colorId);
        }
        if (gainMap != null) {
            var props = new ArrayList<HeifWriter.Property>();
            props.add(nclx(gainMapColor));
            // the orientation goes on both inputs of the tone map item and not on the tone map item itself
            props.addAll(orientation);
            var gainMapId = addImage(writer, codec, gainMapImage, true, props);
            addToneMap(writer, colorId, gainMapId, image.width(), image.height(), gainMap);
        }
        if (alphaId != 0) {
            writer.reference("auxl", alphaId, colorId);
            if (options.premultipliedAlpha()) {
                writer.reference("prem", colorId, alphaId);
            }
        }
        writer.addMetadata(colorId, options.exif().orElse(null), options.xmp().orElse(null));
        return writer.write();
    }

    /**
     * Adds the tone map derived image item of a gain map, deriving the alternate rendition from the color item and
     * the gain map item, and the alternatives group that prefers it to the color item.
     *
     * @param writer the file
     * @param colorId the color item, the base rendition
     * @param gainMapId the gain map item
     * @param width the picture width
     * @param height the picture height
     * @param gainMap the gain map, whose metadata, alternate color and light level the item carries
     */
    private static void addToneMap(HeifWriter writer, int colorId, int gainMapId, int width, int height,
                                   GainMap gainMap) throws MediaException.CapacityExceeded {
        var properties = new ArrayList<HeifWriter.Property>();
        properties.add(HeifWriter.ispe(width, height));
        gainMap.alternateProfile().ifPresent(profile -> {
            var info = profile.colorInfo();
            if (info.isPresent()) {
                properties.add(nclx(info.get()));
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
     * {@return the {@code nclx} color property of a color description}
     *
     * @param color the description
     */
    private static HeifWriter.Property nclx(ColorInfo color) {
        return HeifWriter.nclx(color.primaries().code(), color.transfer().code(), color.matrix().code(),
                color.range() == ColorRange.FULL);
    }

    /**
     * {@return whether a picture holds gray samples only: a monochrome planar picture or a gray channel picture}
     *
     * @param picture the picture to test
     */
    private static boolean gray(Picture picture) {
        return switch (picture) {
            case YuvPicture yuv -> yuv.chromaFormat() == ChromaFormat.MONOCHROME;
            case Yuv16Picture yuv -> yuv.chromaFormat() == ChromaFormat.MONOCHROME;
            case ChannelPicture channels -> channels.layout().colorModel() == ColorModel.GRAY;
            default -> false;
        };
    }

    /**
     * Adds a coded image: one coded image item, or a grid item over hidden coded image items.
     *
     * @param writer the file
     * @param codec the codec of the coded items
     * @param image the coded image
     * @param hidden whether the image item (the grid item of a grid) is hidden
     * @param properties the descriptive properties after the codec configuration, then the transformative ones
     * @return the identifier of the image item
     */
    private static int addImage(HeifWriter writer, HeicCodec codec, Image image, boolean hidden,
                                List<HeifWriter.Property> properties) throws MediaException.CapacityExceeded {
        var type = HeicCoding.itemType(codec);
        if (image.columns() == 0) {
            var coded = image.cells().getFirst();
            return writer.addItem(type, coded.data(), hidden, imageProperties(codec, coded.config(), image.depth(),
                    image.channels(), coded.width(), coded.height(), properties, image.width(), image.height()));
        }
        var cellIds = new int[image.cells().size()];
        for (var i = 0; i < cellIds.length; i++) {
            var coded = image.cells().get(i);
            cellIds[i] = writer.addItem(type, coded.data(), true, imageProperties(codec, coded.config(), image.depth(),
                    image.channels(), coded.width(), coded.height(), List.of(), coded.width(), coded.height()));
        }
        var props = new ArrayList<HeifWriter.Property>();
        props.add(HeifWriter.ispe(image.width(), image.height()));
        props.add(HeifWriter.pixi(image.depth(), image.channels()));
        props.addAll(properties);
        var gridId = writer.addIdatItem("grid", HeifWriter.grid(image.rows(), image.columns(), image.width(),
                image.height()), hidden, props.toArray(HeifWriter.Property[]::new));
        writer.reference("dimg", gridId, cellIds);
        return gridId;
    }

    /**
     * Returns the properties of a coded image item: its spatial extents, pixel information and codec configuration
     * property, the given descriptive properties, a clean aperture when the displayed size is smaller than the
     * coded one, and the given rotation and mirroring, in that order.
     *
     * @param codec the codec of the item
     * @param config the decoder configuration record of the image
     * @param depth the bit depth
     * @param channels the channels of the image, 1 for monochrome or 3
     * @param codedWidth the reconstructed width
     * @param codedHeight the reconstructed height
     * @param properties the descriptive properties after the codec configuration, then the transformative ones
     * @param width the displayed width
     * @param height the displayed height
     * @return the properties
     */
    static HeifWriter.Property[] imageProperties(HeicCodec codec, byte[] config, int depth, int channels,
                                                 int codedWidth, int codedHeight, List<HeifWriter.Property> properties,
                                                 int width, int height) {
        var props = new ArrayList<HeifWriter.Property>();
        props.add(HeifWriter.ispe(codedWidth, codedHeight));
        props.add(HeifWriter.pixi(depth, channels));
        props.add(HeifWriter.configuration(HeicCoding.configurationType(codec), config));
        var transformative = new ArrayList<HeifWriter.Property>();
        for (var property : properties) {
            (isTransformative(property) ? transformative : props).add(property);
        }
        if (width != codedWidth || height != codedHeight) {
            props.add(HeifWriter.clap(width, height, codedWidth, codedHeight));
        }
        props.addAll(transformative);
        return props.toArray(HeifWriter.Property[]::new);
    }

    /**
     * Returns whether a property transforms the reconstructed image: a rotation or a mirroring.
     *
     * @param property the serialized property box
     * @return {@code true} for {@code irot} and {@code imir}
     */
    private static boolean isTransformative(HeifWriter.Property property) {
        var box = property.box();
        var type = new String(box, 4, 4, StandardCharsets.US_ASCII);
        return type.equals("irot") || type.equals("imir");
    }
}

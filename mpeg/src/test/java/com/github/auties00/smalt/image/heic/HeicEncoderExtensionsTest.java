package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AuxiliaryImageType;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gainmap.GainMapChannel;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.heic.HeicReference.Planes;
import com.github.auties00.smalt.image.heic.internal.StillDecoder;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Quality;
import com.github.auties00.smalt.testkit.Scratch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;

import static com.github.auties00.smalt.image.heic.HeicSamples.fast;
import static com.github.auties00.smalt.image.heic.HeicSamples.parse;
import static com.github.auties00.smalt.image.heic.HeicSamples.rgba;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the HEIC encoder beyond 8 and 10-bit 4:2:0 HEVC: 12-bit images, lossy monochrome, 4:2:2 and 4:4:4 images,
 * AVC-coded files (ISO/IEC 23008-12 Annex E), thumbnails, auxiliary images such as depth maps, and gain maps with
 * their tone map item and alternatives group. Every coded item is decoded by ffmpeg, whose samples must equal those
 * of {@link HeicDecoder}, and the file structure is checked with the strict HEIF parser.
 */
@DisplayName("HEIC encoder: formats, AVC, thumbnails, auxiliary images and gain maps")
class HeicEncoderExtensionsTest {
    private static final ImageDecoderOptions WIDE = ImageDecoderOptions.builder().highBitDepth(true).build();

    private static Path directory;

    private static synchronized Path directory() throws IOException {
        if (directory == null) {
            directory = Scratch.directory("heic-encoder-extensions");
        }
        return directory;
    }

    /** The codecs, chroma formats and depths of the format matrix. */
    static Stream<Arguments> formats() {
        var arguments = new ArrayList<Arguments>();
        for (var codec : HeicCodec.values()) {
            for (var format : List.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420, ChromaFormat.YUV422,
                    ChromaFormat.YUV444)) {
                for (var depth : List.of(8, 10, 12)) {
                    arguments.add(Arguments.of(codec, format, depth));
                }
            }
        }
        return arguments.stream();
    }

    /** {@return the profile the encoder signals: {@code general_profile_idc} for HEVC, {@code profile_idc} for AVC} */
    static int expectedProfile(HeicCodec codec, ChromaFormat format, int depth) {
        if (codec == HeicCodec.HEVC) {
            if (format != ChromaFormat.YUV420 || depth == 12) {
                return 4;
            }
            return depth == 8 ? 3 : 2;
        }
        if (depth == 12 || format == ChromaFormat.YUV444) {
            return 244;
        }
        if (format == ChromaFormat.YUV422) {
            return 122;
        }
        return depth == 8 ? 100 : 110;
    }

    /** Decodes a file with Smalt at its depth. */
    static Picture smalt(byte[] file) throws IOException, MediaException, InterruptedException {
        return HeicDecoder.decode(MediaSource.of(file), WIDE).picture();
    }

    /**
     * Decodes one coded item with ffmpeg at the size its stream codes, then crops it from the top left corner to the
     * size of the picture Smalt decoded, as the item's clean aperture does.
     */
    static Planes ffmpeg(byte[] bytes, HeifItem item, Planes actual) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, MediaException.Unsupported.Feature, MediaException.Unsupported,
            InterruptedException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var data = parse(bytes).readItem(MediaSource.of(bytes), item, MediaLimits.DEFAULT);
        var extent = item.property(HeifProperty.SpatialExtent.class);
        var width = (int) extent.width();
        var height = (int) extent.height();
        String demuxer;
        byte[] stream;
        if (item.type().equals("avc1")) {
            demuxer = "h264";
            stream = HeicReference.annexBAvc(item.property(HeifProperty.AvcConfiguration.class).record(),
                    List.of(data));
        } else {
            demuxer = "hevc";
            stream = HeicReference.annexB(item.property(HeifProperty.HevcConfiguration.class).record(),
                    List.of(data));
        }
        var nclx = item.property(HeifProperty.ColorNclx.class);
        if (nclx != null && nclx.matrix() == 0) {
            return gbr(demuxer, stream, width, height, actual.depth()).crop(0, 0, actual.width(), actual.height());
        }
        return HeicReference.decode(demuxer, stream, 1, width, height, actual.format(), actual.depth())
                .crop(0, 0, actual.width(), actual.height());
    }

    /**
     * Decodes a 4:4:4 stream of the identity matrix, which ffmpeg outputs as planar G, B and R, the planes of the
     * stream, rather than converting it to Y'CbCr.
     */
    static Planes gbr(String demuxer, byte[] stream, int width, int height, int depth) throws IOException {
        var raw = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), stream, List.of("-v", "error", "-f", demuxer,
                "-i", "pipe:0", "-f", "rawvideo", "-pix_fmt", depth == 8 ? "gbrp" : "gbrp" + depth + "le", "-"));
        var bytes = depth == 8 ? 1 : 2;
        var size = width * height;
        assertEquals(3L * size * bytes, raw.length, "ffmpeg's GBR picture");
        var planes = new int[4][];
        for (var plane = 0; plane < 3; plane++) {
            planes[plane] = new int[size];
            for (var i = 0; i < size; i++) {
                var at = (plane * size + i) * bytes;
                planes[plane][i] = bytes == 1 ? raw[at] & 0xFF : (raw[at] & 0xFF) | (raw[at + 1] & 0xFF) << 8;
            }
        }
        return new Planes(width, height, ChromaFormat.YUV444, depth, planes);
    }

    static Path save(String name, byte[] data) throws IOException {
        return Files.write(directory().resolve(name), data);
    }

    /** Returns a 12-bit planar picture of a chroma format holding noise over a gradient. */
    static Yuv16Picture yuv12(int width, int height, ChromaFormat format, long seed) {
        var picture = Yuv16Picture.allocate(width, height, format, 12, false, ColorInfo.BT709_LIMITED);
        var random = new Random(seed);
        var planes = format.hasChroma() ? new short[][]{picture.y(), picture.u(), picture.v()}
                : new short[][]{picture.y()};
        for (var plane = 0; plane < planes.length; plane++) {
            for (var i = 0; i < planes[plane].length; i++) {
                planes[plane][i] = (short) (256 + (i * 7 + plane * 300) % 3000 + random.nextInt(512));
            }
        }
        return picture;
    }

    /** Returns an 8-bit monochrome picture of a smooth ramp, a depth map. */
    static YuvPicture depthMap(int width, int height) {
        var picture = YuvPicture.allocate(width, height, ChromaFormat.MONOCHROME, false, ColorInfo.JPEG);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                picture.y()[y * picture.yStride() + x] = (byte) (x * 255 / width / 2 + y * 255 / height / 2);
            }
        }
        return picture;
    }

    @Nested
    @DisplayName("bit depths and chroma formats")
    class Formats {
        @ParameterizedTest(name = "{0} {1} {2}-bit")
        @MethodSource("com.github.auties00.smalt.image.heic.HeicEncoderExtensionsTest#formats")
        @DisplayName("a lossy image is coded in its profile, and ffmpeg decodes it to Smalt's samples")
        void lossy(HeicCodec codec, ChromaFormat format, int depth) throws IOException, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.Malformed, MediaException, MediaException.CapacityExceeded,
                InterruptedException {
            var source = rgba(45, 31, 0, false);
            var bytes = HeicEncoder.encode(source, fast().codec(codec).chromaFormat(format).bitDepth(depth).build());
            var file = parse(bytes);
            var primary = file.primaryItem();
            var extended = codec == HeicCodec.HEVC && (depth != 8 || format != ChromaFormat.YUV420);
            var brand = codec == HeicCodec.AVC ? "avci" : extended ? "heix" : "heic";
            assertEquals(brand, file.majorBrand());
            assertTrue(file.brands().containsAll(List.of("mif1", brand, "miaf")), file.brands().toString());
            if (codec == HeicCodec.AVC) {
                assertEquals("avc1", primary.type());
                var avcC = primary.property(HeifProperty.AvcConfiguration.class).record();
                assertEquals(expectedProfile(codec, format, depth), avcC[1] & 0xFF, "profile_idc");
            } else {
                assertEquals("hvc1", primary.type());
                var hvcC = primary.property(HeifProperty.HevcConfiguration.class).record();
                assertEquals(expectedProfile(codec, format, depth), HeicSamples.profileIdc(hvcC));
                assertEquals(depth, HeicSamples.bitDepth(hvcC));
            }
            var channels = format == ChromaFormat.MONOCHROME ? 1 : 3;
            assertEquals(channels, primary.property(HeifProperty.PixelInformation.class).depths().length);
            var decoded = smalt(bytes);
            assertEquals(45, decoded.width());
            assertEquals(31, decoded.height());
            assertEquals(depth, decoded.bitDepth());
            var actual = Planes.of(decoded);
            assertEquals(format, actual.format());
            HeicStructureTest.assertPlanes(ffmpeg(bytes, primary, actual), actual);
            if (format != ChromaFormat.MONOCHROME) {
                var psnr = Quality.psnr(source, ImageOps.toRgba(decoded));
                assertTrue(psnr > 34, "PSNR " + psnr);
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(HeicCodec.class)
        @DisplayName("lossless 12-bit planar pictures of every chroma format keep their exact samples")
        void lossless12(HeicCodec codec) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, InterruptedException {
            for (var format : List.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420, ChromaFormat.YUV422,
                    ChromaFormat.YUV444)) {
                var source = yuv12(37, 21, format, format.ordinal());
                var options = fast().codec(codec).lossless(true).bitDepth(12).chromaFormat(format).build();
                var decoded = assertInstanceOf(Yuv16Picture.class, smalt(HeicEncoder.encode(source, options)));
                assertEquals(12, decoded.bitDepth());
                HeicStructureTest.assertPlanes(Planes.of(source), Planes.of(decoded));
            }
        }

        @Test
        @DisplayName("a lossless request through Images codes a 12-bit planar picture at 12 bits, exactly")
        void provider() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = yuv12(29, 17, ChromaFormat.YUV420, 5);
            var bytes = Images.encode(source, ImageFormat.HEIC, ImageEncoderOptions.lossless());
            var hvcC = parse(bytes).primaryItem().property(HeifProperty.HevcConfiguration.class).record();
            assertEquals(12, HeicSamples.bitDepth(hvcC));
            HeicStructureTest.assertPlanes(Planes.of(source), Planes.of(smalt(bytes)));
        }

        @Test
        @DisplayName("a lossy 4:4:4 image may signal the identity matrix, coding G, B and R")
        void identity() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, MediaException,
                MediaException.CapacityExceeded, InterruptedException {
            var source = rgba(40, 24, 1, false);
            var options = fast().chromaFormat(ChromaFormat.YUV444)
                    .color(ColorInfo.JPEG.withMatrix(MatrixCoefficients.IDENTITY))
                    .build();
            var decoded = assertInstanceOf(YuvPicture.class, smalt(HeicEncoder.encode(source, options)));
            assertEquals(MatrixCoefficients.IDENTITY, decoded.color().matrix());
            assertTrue(Quality.psnr(source, ImageOps.toRgba(decoded)) > 38);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(HeicCodec.class)
        @DisplayName("a 12-bit 4:2:2 animation plays every frame as ffmpeg decodes its track")
        void animation(HeicCodec codec) throws IOException, MediaException, MediaException.Unsupported,
                InterruptedException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var options = fast().codec(codec).bitDepth(12).chromaFormat(ChromaFormat.YUV422).build();
            var bytes = HeicSequenceEncoderTest.animation(48, 32, options, HeicSequenceEncoderTest.constant(6, 40_000),
                    -1);
            var file = parse(bytes);
            assertTrue(file.brands().contains(codec == HeicCodec.AVC ? "avcs" : "hevx"), file.brands().toString());
            var path = save("animation-" + codec + ".heic", bytes);
            var expected = HeicReference.decodeFile(path, 48, 32, ChromaFormat.YUV422, 12, true);
            var color = ((Yuv16Picture) smalt(bytes)).color();
            try (var reader = HeicDecoder.openAnimation(MediaSource.of(bytes), WIDE)) {
                for (var i = 0; i < expected.size(); i++) {
                    var want = asPicture(expected.get(i), color);
                    assertArrayEquals(ImageOps.toRgba16(want).pixels(),
                            ImageOps.toRgba16(reader.read().picture()).pixels(), "frame " + i);
                }
            }
            assertEquals(6, expected.size());
        }
    }

    @Nested
    @DisplayName("AVC images")
    class Avc {
        @Test
        @DisplayName("a grid with an alpha grid codes every tile as a hidden avc1 item that ffmpeg decodes")
        void grid() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
            var source = rgba(150, 100, 0, true);
            var bytes = HeicEncoder.encode(source, fast().codec(HeicCodec.AVC).gridTileSize(64).build());
            var file = parse(bytes);
            assertEquals("grid", file.primaryItem().type());
            var tiles = file.primaryItem().references("dimg");
            assertEquals(6, tiles.length);
            for (var id : tiles) {
                var tile = file.item(id);
                assertEquals("avc1", tile.type());
                assertTrue(tile.isHidden());
            }
            var tile = file.item(tiles[4]);
            var actual = Planes.of(StillDecoder.decode(MediaSource.of(bytes), file, tile, MediaLimits.DEFAULT, true)
                    .picture());
            HeicStructureTest.assertPlanes(ffmpeg(bytes, tile, actual), actual);
            var decoded = ImageOps.toRgba(smalt(bytes));
            assertTrue(decoded.hasAlpha());
            assertTrue(Quality.psnr(source, decoded) > 30);
        }

        @Test
        @DisplayName("an AVC animation with alpha plays back, its avc1 tracks announced by the avcs brand")
        void animation() throws IOException, MediaException.LimitExceeded, MediaException.Malformed, MediaException,
                InterruptedException {
            var options = fast().codec(HeicCodec.AVC).build();
            var bytes = HeicSequenceEncoderTest.animation(40, 30, options, HeicSequenceEncoderTest.constant(5, 50_000),
                    2);
            var file = parse(bytes);
            assertEquals("avci", file.majorBrand());
            assertTrue(file.brands().containsAll(List.of("msf1", "avcs", "iso8")), file.brands().toString());
            assertEquals("avc1", file.primaryItem().type());
            var frames = HeicSequenceEncoderTest.play(bytes);
            assertEquals(5, frames.size());
            for (var i = 0; i < frames.size(); i++) {
                var frame = assertInstanceOf(RgbaPicture.class, frames.get(i).picture());
                var psnr = Quality.psnr(rgba(40, 30, i, i >= 2), frame);
                assertTrue(psnr > 30, "frame " + i + " PSNR " + psnr);
            }
        }
    }

    @Nested
    @DisplayName("thumbnails")
    class Thumbnails {
        @ParameterizedTest(name = "{0}")
        @EnumSource(HeicCodec.class)
        @DisplayName("each size smaller than the picture adds a thmb item that the size hint picks and ffmpeg decodes")
        void sizes(HeicCodec codec) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var source = rgba(200, 120, 0, true);
            var bytes = HeicEncoder.encode(source, fast().codec(codec).thumbnails(96, 48, 500).build());
            var file = parse(bytes);
            var thumbnails = file.thumbnailsOf(file.primaryItem().id());
            assertEquals(2, thumbnails.size());
            var first = thumbnails.getFirst().property(HeifProperty.SpatialExtent.class);
            assertEquals(96, first.width());
            assertEquals(58, first.height());
            for (var thumbnail : thumbnails) {
                assertEquals(1, file.auxiliariesOf(thumbnail.id()).size(), "the thumbnail's alpha item");
            }
            var hinted = HeicDecoder.decode(MediaSource.of(bytes), ImageDecoderOptions.ofMinimumSize(90, 50)
                    .toBuilder().highBitDepth(true).build());
            assertEquals(96, hinted.picture().width());
            assertEquals(200, hinted.sourceWidth());
            var item = thumbnails.getFirst();
            var actual = Planes.of(StillDecoder.decode(MediaSource.of(bytes), file, item, MediaLimits.DEFAULT, true)
                    .picture());
            HeicStructureTest.assertPlanes(ffmpeg(bytes, item, actual), withoutAlpha(actual));
            var scaled = ImageOps.toRgba(ImageOps.resize(source, 96, 58,
                    com.github.auties00.smalt.image.ops.ResizeFilter.AREA));
            assertTrue(Quality.psnr(scaled, ImageOps.toRgba(hinted.picture())) > 30);
        }
    }

    /** Returns planes without their alpha plane. */
    static Planes withoutAlpha(Planes planes) {
        var copy = planes.planes().clone();
        copy[3] = null;
        return new Planes(planes.width(), planes.height(), planes.format(), planes.depth(), copy);
    }

    @Nested
    @DisplayName("auxiliary images")
    class Auxiliary {
        @ParameterizedTest(name = "{0}")
        @EnumSource(HeicCodec.class)
        @DisplayName("a depth map of its own size is a monochrome auxl item listed as a depth image")
        void depth(HeicCodec codec) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var map = depthMap(64, 40);
            var bytes = HeicEncoder.encode(rgba(128, 80, 0, false), List.of(HeicAuxiliaryPicture.depth(map)),
                    fast().codec(codec).build());
            var listed = HeicDecoder.auxiliaryImages(MediaSource.of(bytes));
            assertEquals(1, listed.size());
            assertEquals(AuxiliaryImageType.DEPTH, listed.getFirst().type());
            assertEquals(HeicAuxiliaryPicture.DEPTH, listed.getFirst().identifier());
            assertEquals(64, listed.getFirst().width());
            var decoded = HeicDecoder.decodeAuxiliaryImage(MediaSource.of(bytes), 0, WIDE).picture();
            var actual = Planes.of(decoded);
            assertEquals(ChromaFormat.MONOCHROME, actual.format());
            var file = parse(bytes);
            var item = file.auxiliariesOf(file.primaryItem().id()).getFirst();
            HeicStructureTest.assertPlanes(ffmpeg(bytes, item, actual), actual);
            var psnr = Quality.psnr(HeicEncoderDifferentialTest.pack(Planes.of(map).planes()[0]),
                    HeicEncoderDifferentialTest.pack(actual.planes()[0]));
            assertTrue(psnr > 38, "PSNR " + psnr);
        }

        @Test
        @DisplayName("a custom type keeps its URN and subtype, and a color auxiliary image keeps its color")
        void custom() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
            var subtype = new byte[]{1, 2, 3};
            var bytes = HeicEncoder.encode(rgba(64, 48, 0, false),
                    List.of(new HeicAuxiliaryPicture("urn:example:matte", rgba(32, 24, 1, false), subtype)),
                    fast().build());
            var file = parse(bytes);
            var item = file.auxiliariesOf(file.primaryItem().id()).getFirst();
            var type = item.property(HeifProperty.AuxiliaryType.class);
            assertEquals("urn:example:matte", type.urn());
            assertArrayEquals(subtype, type.subtype());
            var listed = HeicDecoder.auxiliaryImages(MediaSource.of(bytes));
            assertEquals(1, listed.size());
            assertEquals(32, listed.getFirst().width());
        }
    }

    @Nested
    @DisplayName("gain maps")
    class GainMaps {
        @ParameterizedTest(name = "{0}")
        @EnumSource(HeicCodec.class)
        @DisplayName("a gray gain map round-trips with its metadata, behind a tmap item the altr group prefers")
        void gray(HeicCodec codec) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var metadata = GainMapMetadata.of(0, 2.5, new GainMapChannel(-0.5, 2.5, 1.2, 0.01, 0.02));
            var image = depthMap(32, 24);
            var level = new ContentLightLevel(1000, 400);
            var alternate = new ColorInfo(MatrixCoefficients.BT2020_NCL, ColorRange.FULL, ColorPrimaries.BT2020,
                    TransferCharacteristics.PQ);
            var gainMap = new GainMap(metadata, image, Optional.of(ColorProfile.of(alternate)), Optional.of(level));
            var source = rgba(64, 48, 0, false);
            var options = fast().codec(codec).build();
            var bytes = HeicEncoder.encode(source, gainMap, options, fast().lossless(true).build());
            var file = parse(bytes);
            assertTrue(file.brands().contains("tmap"), file.brands().toString());
            var primary = file.primaryItem();
            var groups = file.entityGroups();
            assertEquals(1, groups.size());
            assertEquals("altr", groups.getFirst().type());
            var tmap = file.item(groups.getFirst().entities()[0]);
            assertEquals("tmap", tmap.type());
            assertEquals(primary.id(), groups.getFirst().entities()[1]);
            var inputs = tmap.references("dimg");
            assertEquals(primary.id(), inputs[0]);
            assertTrue(file.item(inputs[1]).isHidden());
            var decoded = HeicDecoder.decodeGainMap(MediaSource.of(bytes)).orElseThrow();
            assertEquals(metadata, decoded.metadata());
            assertEquals(level, decoded.alternateLightLevel().orElseThrow());
            assertEquals(ColorPrimaries.BT2020,
                    decoded.alternateProfile().orElseThrow().colorInfo().orElseThrow().primaries());
            assertArrayEquals(Planes.of(image).planes()[0], Planes.of(decoded.image()).planes()[0]);
            var plain = HeicEncoder.encode(source, options);
            HeicStructureTest.assertPlanes(Planes.of(smalt(plain)), Planes.of(smalt(bytes)));
        }

        @Test
        @DisplayName("a color gain map is a 4:4:4 identity image that ffmpeg decodes to Smalt's samples")
        void color() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
            var metadata = GainMapMetadata.of(0, 1, GainMapChannel.of(0, 1));
            var gainImage = rgba(32, 24, 3, false);
            var bytes = HeicEncoder.encode(rgba(64, 48, 0, false), new GainMap(metadata, gainImage));
            var file = parse(bytes);
            var tmap = file.item(file.entityGroups().getFirst().entities()[0]);
            var item = file.item(tmap.references("dimg")[1]);
            var nclx = item.property(HeifProperty.ColorNclx.class);
            assertEquals(0, nclx.matrix(), "the identity matrix");
            assertTrue(nclx.fullRange());
            assertEquals("heix", file.majorBrand(), "a 4:4:4 image needs the heix brand");
            var actual = Planes.of(StillDecoder.decode(MediaSource.of(bytes), file, item, MediaLimits.DEFAULT, true)
                    .picture());
            assertEquals(ChromaFormat.YUV444, actual.format());
            HeicStructureTest.assertPlanes(ffmpeg(bytes, item, actual), actual);
            var decoded = HeicDecoder.decodeGainMap(MediaSource.of(bytes)).orElseThrow();
            assertTrue(Quality.psnr(gainImage, ImageOps.toRgba(decoded.image())) > 30);
            assertFalse(file.item(tmap.references("dimg")[0]).isHidden());
        }
    }

    /** Builds the planar picture of ffmpeg's planes with a color description. */
    static com.github.auties00.smalt.image.Picture asPicture(HeicReference.Planes planes, ColorInfo color) {
        var format = planes.format();
        var chromaWidth = format.chromaWidth(planes.width());
        if (planes.depth() == 8) {
            var builder = com.github.auties00.smalt.image.YuvPicture.builder().size(planes.width(), planes.height())
                    .chromaFormat(format).color(color).luma(bytes(planes.planes()[0]), planes.width());
            if (format.hasChroma()) {
                builder.chroma(bytes(planes.planes()[1]), bytes(planes.planes()[2]), chromaWidth);
            }
            return builder.build();
        }
        var builder = Yuv16Picture.builder().size(planes.width(), planes.height()).chromaFormat(format)
                .bitDepth(planes.depth()).color(color).luma(shorts(planes.planes()[0]), planes.width());
        if (format.hasChroma()) {
            builder.chroma(shorts(planes.planes()[1]), shorts(planes.planes()[2]), chromaWidth);
        }
        return builder.build();
    }

    private static byte[] bytes(int[] samples) {
        var out = new byte[samples.length];
        for (var i = 0; i < out.length; i++) {
            out[i] = (byte) samples[i];
        }
        return out;
    }

    private static short[] shorts(int[] samples) {
        var out = new short[samples.length];
        for (var i = 0; i < out.length; i++) {
            out[i] = (short) samples[i];
        }
        return out;
    }
}

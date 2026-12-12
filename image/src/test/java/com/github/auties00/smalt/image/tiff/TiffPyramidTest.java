package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers reduced-resolution levels and Cloud Optimized GeoTIFF writing: the levels decode in libtiff (tiffcp
 * of each main-chain directory, tiffinfo of each sub-directory) and in Smalt to the cascade of resamplings the
 * options describe, and a cloud-optimized file has the layout of GDAL's COG driver: its structural metadata
 * byte for byte as in GDAL's golden files, the directories before the data, the tiles of the smallest level
 * first, each with its size leader and repeated trailer. GDAL's golden COG files decode like libtiff.
 */
class TiffPyramidTest {
    private static final Pattern TILE_OFFSETS = Pattern.compile("TileOffsets \\(324\\) \\S+ \\(\\d+\\) \\d+<([^>]*)>");
    private static final Pattern TILE_COUNTS = Pattern.compile("TileByteCounts \\(325\\) \\S+ \\(\\d+\\) \\d+<([^>]*)>");
    private static final Pattern DIRECTORY = Pattern.compile("Directory \\d+: offset (\\d+)");

    /** The levels the encoder must write: each resampled from the one above it, halving the size. */
    private static List<Picture> cascade(Picture picture, int count, ResizeFilter filter)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var levels = new ArrayList<Picture>();
        levels.add(picture);
        var level = picture;
        for (var i = 0; i < count; i++) {
            level = ImageOps.resize(level, (level.width() + 1) / 2, (level.height() + 1) / 2, filter);
            levels.add(level);
        }
        return levels;
    }

    private static byte[] rgba(Picture picture) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        var packed = ImageOps.toRgba(picture);
        var out = new byte[packed.width() * packed.height() * 4];
        for (var y = 0; y < packed.height(); y++) {
            System.arraycopy(packed.pixels(), y * packed.stride(), out, y * packed.width() * 4, packed.width() * 4);
        }
        return out;
    }

    private static byte[] libtiffDirectory(byte[] file, int directory) throws IOException {
        var in = LibTiff.write("pyramid.tif", file);
        var out = LibTiff.temp("pyramid-dir.tif");
        LibTiff.run("tiffcp", List.of(in + "," + directory, out.toString()));
        var rgba = LibTiff.rgba(LibTiff.read(out));
        assertNotNull(rgba, "libtiff decodes directory " + directory);
        return rgba;
    }

    @Test
    @DisplayName("levels in the main chain decode in libtiff to the resampled cascade, and serve Smalt's size hint")
    void mainChain() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffcp", "tiff2rgba");
        var picture = TiffEncoderTest.picture(101, 67, false, false, 11);
        var options = TiffEncoderOptions.builder().overviews(3)
                .overviewPlacement(TiffEncoderOptions.OverviewPlacement.MAIN_CHAIN).build();
        var file = TiffEncoder.encode(picture, options);
        var levels = cascade(picture, 3, ResizeFilter.AREA);
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(4, pages.pageCount());
            for (var i = 0; i < 4; i++) {
                var page = pages.page(i);
                assertEquals(levels.get(i).width(), page.width());
                assertEquals(levels.get(i).height(), page.height());
                assertEquals(i > 0, page.isReducedResolution());
                assertArrayEquals(rgba(levels.get(i)), libtiffDirectory(file, i), "libtiff, level " + i);
                assertArrayEquals(rgba(levels.get(i)), rgba(pages.read(i).picture()), "Smalt, level " + i);
            }
        }
        var hinted = TiffDecoder.decode(MediaSource.of(file), ImageDecoderOptions.ofMinimumSize(20, 15));
        assertEquals(26, hinted.picture().width());
        assertEquals(101, hinted.sourceWidth());
        assertArrayEquals(rgba(levels.get(2)), rgba(hinted.picture()));
    }

    @Test
    @DisplayName("levels in SubIFDs keep the main chain to the pages, and libtiff reads each sub-directory")
    void subIfds() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffinfo");
        var first = TiffEncoderTest.picture(90, 60, true, false, 12);
        var second = TiffEncoderTest.picture(40, 40, false, true, 13);
        var options = TiffEncoderOptions.builder().compression(TiffCompression.DEFLATE).overviews(2).tiles(32, 32).build();
        var file = TiffEncoder.encode(List.of(first, second), options);
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(2, pages.pageCount());
            for (var index = 0; index < 2; index++) {
                var source = index == 0 ? first : second;
                var levels = cascade(source, 2, ResizeFilter.AREA);
                var subIfds = pages.tags(index).stream().filter(tag -> tag.number() == 330).findFirst().orElseThrow();
                assertEquals(2, subIfds.count());
                for (var level = 1; level <= 2; level++) {
                    var info = new String(LibTiff.run("tiffinfo", List.of("-o", String.valueOf(subIfds.longs()[level - 1]),
                            LibTiff.write("sub.tif", file).toString())), StandardCharsets.ISO_8859_1);
                    var expected = levels.get(level);
                    assertTrue(info.contains("Image Width: " + expected.width() + " Image Length: " + expected.height()),
                            info);
                    assertTrue(info.contains("reduced-resolution image"), info);
                    var hinted = TiffDecoder.openPages(MediaSource.of(file),
                            ImageDecoderOptions.ofMinimumSize(expected.width(), expected.height())).read(index);
                    assertEquals(expected.width(), hinted.picture().width());
                    assertArrayEquals(rgba(expected), rgba(hinted.picture()), "page " + index + " level " + level);
                }
                assertArrayEquals(rgba(source), rgba(pages.read(index).picture()));
            }
        }
    }

    @Test
    @DisplayName("the automatic number of levels stops at the first that fits a tile, or 256 pixels for strips")
    void automaticCount() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        var picture = RgbaPicture.allocate(1000, 600, false);
        var tiled = TiffEncoder.encode(picture, TiffEncoderOptions.builder().tiles(256, 256).automaticOverviews()
                .overviewPlacement(TiffEncoderOptions.OverviewPlacement.MAIN_CHAIN).build());
        var stripped = TiffEncoder.encode(picture, TiffEncoderOptions.builder().automaticOverviews()
                .overviewPlacement(TiffEncoderOptions.OverviewPlacement.MAIN_CHAIN).build());
        var tiny = TiffEncoder.encode(RgbaPicture.allocate(3, 1, false), TiffEncoderOptions.builder().overviews(5)
                .overviewPlacement(TiffEncoderOptions.OverviewPlacement.MAIN_CHAIN).build());
        try (var a = TiffDecoder.openPages(MediaSource.of(tiled));
             var b = TiffDecoder.openPages(MediaSource.of(stripped));
             var c = TiffDecoder.openPages(MediaSource.of(tiny))) {
            // 1000x600 -> 500x300 -> 250x150 (fits 256x256)
            assertEquals(3, a.pageCount());
            // 1000x600 -> 500x300 -> 250x150 (within 256)
            assertEquals(3, b.pageCount());
            assertEquals(250, a.page(2).width());
            // 3x1 -> 2x1 -> 1x1, then no smaller level
            assertEquals(3, c.pageCount());
            assertEquals(1, c.page(2).width());
        }
    }

    @ParameterizedTest(name = "bigTiff={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a Cloud Optimized GeoTIFF has GDAL's layout and decodes in libtiff level by level")
    void cloudOptimized(boolean bigTiff) throws IOException, MediaException, MediaException.Unsupported,
            InterruptedException {
        LibTiff.assume("tiffcp", "tiff2rgba", "tiffdump");
        var picture = TiffEncoderTest.picture(300, 200, false, false, 14);
        var geo = TiffDecoder.openPages(MediaSource.of(Files.readAllBytes(Conformance.vector("tiff-gdal-byte.tif"))))
                .page(0).geoTiff().orElseThrow();
        var options = TiffEncoderOptions.builder().compression(TiffCompression.DEFLATE).tiles(64, 64).geoTiff(geo)
                .cloudOptimized(true).bigTiff(bigTiff).build();
        var file = TiffEncoder.encode(picture, options);
        // 300x200 -> 150x100 -> 75x50 -> 38x25 (fits 64x64)
        var levels = cascade(picture, 3, ResizeFilter.AREA);
        var header = bigTiff ? 16 : 8;
        var golden = Files.readAllBytes(Conformance.vector("tiff-gdal-byte_little_endian_golden.tif"));
        // GDAL's structural metadata, from the end of the classic header to its first directory
        var ghost = Arrays.copyOfRange(golden, 8, 8 + 183);
        assertArrayEquals(ghost, Arrays.copyOfRange(file, header, header + ghost.length), "structural metadata");
        var dump = new String(LibTiff.run("tiffdump", List.of("-m", "4096", LibTiff.write("cog.tif", file).toString())),
                StandardCharsets.ISO_8859_1);
        var directories = new ArrayList<Long>();
        var matcher = DIRECTORY.matcher(dump);
        while (matcher.find()) {
            directories.add(Long.parseLong(matcher.group(1)));
        }
        assertEquals(4, directories.size());
        assertEquals((header + ghost.length + 1) & ~1L, directories.getFirst(), "the first directory follows the metadata");
        var offsets = all(TILE_OFFSETS, dump);
        var counts = all(TILE_COUNTS, dump);
        var firstTile = offsets.stream().flatMapToLong(Arrays::stream).min().orElseThrow();
        assertTrue(directories.stream().allMatch(offset -> offset < firstTile), "directories before the data");
        // the tiles of the smallest level come first, each level's in row-major order, back to back
        var expectedAt = firstTile;
        for (var level = 3; level >= 0; level--) {
            for (var tile = 0; tile < offsets.get(level).length; tile++) {
                var at = offsets.get(level)[tile];
                var size = counts.get(level)[tile];
                assertEquals(expectedAt, at, "level " + level + " tile " + tile);
                var leader = (file[(int) at - 4] & 0xFF) | (file[(int) at - 3] & 0xFF) << 8
                        | (file[(int) at - 2] & 0xFF) << 16 | (file[(int) at - 1] & 0xFF) << 24;
                assertEquals(size, leader, "leader");
                assertArrayEquals(Arrays.copyOfRange(file, (int) (at + size - 4), (int) (at + size)),
                        Arrays.copyOfRange(file, (int) (at + size), (int) (at + size + 4)), "trailer");
                expectedAt = at + size + 8;
            }
        }
        assertEquals(file.length + 4, expectedAt, "the last tile ends the file");
        for (var level = 0; level <= 3; level++) {
            assertArrayEquals(rgba(levels.get(level)), libtiffDirectory(file, level), "level " + level);
        }
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            assertEquals(geo, pages.page(0).geoTiff().orElseThrow());
            assertTrue(pages.page(1).geoTiff().isEmpty(), "levels carry no georeferencing");
        }
    }

    @Test
    @DisplayName("a cloud-optimized encoder takes one page and tiles strips at 512 pixels")
    void cloudOptimizedOnePage() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        var options = TiffEncoderOptions.builder().cloudOptimized(true).build();
        assertEquals(512, options.tileWidth().orElseThrow());
        assertTrue(options.overviews().isEmpty(), "automatic levels");
        assertEquals(TiffEncoderOptions.OverviewPlacement.MAIN_CHAIN, options.overviewPlacement());
        var sink = com.github.auties00.smalt.io.MediaSink.memory();
        var encoder = new TiffEncoder(options, sink);
        encoder.addPage(RgbaPicture.allocate(600, 600, false));
        assertThrows(IllegalStateException.class, () -> encoder.addPage(RgbaPicture.allocate(8, 8, false)));
        encoder.finish();
        try (var pages = TiffDecoder.openPages(MediaSource.of(sink.toByteArray()))) {
            // 600x600 -> 300x300 (fits 512)
            assertEquals(2, pages.pageCount());
        }
        assertThrows(IllegalArgumentException.class, () -> TiffEncoderOptions.builder().overviews(-2).build());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"tiff-gdal-byte_little_endian_golden.tif",
            "tiff-gdal-byte_little_endian_blocksize_16_predictor_standard_golden.tif", "tiff-gdal-byte_with_ovr.tif"})
    @DisplayName("GDAL's COG and overview files decode like libtiff, every level")
    void gdalFiles(String name) throws IOException, MediaException, InterruptedException {
        LibTiff.assume("tiffcp", "tiff2rgba");
        var file = Files.readAllBytes(Conformance.vector(name));
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            for (var i = 0; i < pages.pageCount(); i++) {
                assertEquals(i > 0, pages.page(i).isReducedResolution());
                assertArrayEquals(libtiffDirectory(file, i), rgba(pages.read(i).picture()), "directory " + i);
            }
        }
    }

    private static List<long[]> all(Pattern pattern, String dump) {
        var result = new ArrayList<long[]>();
        var matcher = pattern.matcher(dump);
        while (matcher.find()) {
            result.add(Arrays.stream(matcher.group(1).trim().split(" ")).mapToLong(Long::parseLong).toArray());
        }
        return result;
    }
}

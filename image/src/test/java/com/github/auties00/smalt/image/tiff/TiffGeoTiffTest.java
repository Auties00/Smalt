package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the GeoTIFF tags and the generic tag access: the georeferencing {@link TiffPage#geoTiff()} reads from
 * GDAL's autotest files against tifffile's reading of them (the hosted {@code tiff-gdal-geotiff-references.json},
 * which tools/testdata/tiff-geotiff/make-references.py writes), the entries {@link TiffPages#tags(int)} lists
 * against libtiff's tiffdump, and the GeoTIFF and extra entries the encoder writes against tiffdump and against
 * the entries of the GDAL file they were copied from.
 */
class TiffGeoTiffTest {
    private static final Pattern DUMP_ENTRY = Pattern.compile(
            "^(?:(\\d+) \\(0x[0-9a-f]+\\)|\\S+ \\((\\d+)\\)) \\S+ \\((\\d+)\\) (\\d+)<(.*)>$");

    private static Map<String, Object> references() throws IOException {
        var json = Files.readString(Conformance.vector("tiff-gdal-geotiff-references.json"), StandardCharsets.UTF_8);
        return MiniJson.object(MiniJson.parse(json));
    }

    static Stream<String> vectors() throws IOException {
        return references().keySet().stream().sorted();
    }

    private static TiffPage page(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            return pages.page(0);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    @DisplayName("reads the georeferencing of GDAL's GeoTIFF files as tifffile reads it")
    void readsLikeTifffile(String name) throws IOException, MediaException, InterruptedException {
        var reference = MiniJson.object(references().get(name));
        var geo = page(Files.readAllBytes(Conformance.vector(name))).geoTiff().orElseThrow();
        var version = MiniJson.doubles(reference.get("version"));
        assertArrayEquals(new int[]{(int) version[0], (int) version[1], (int) version[2]}, geo.version(), "version");
        assertArrayEquals(MiniJson.doubles(reference.get("pixelScale")), geo.pixelScale().orElse(null), "pixel scale");
        assertArrayEquals(MiniJson.doubles(reference.get("tiePoints")), geo.tiePoints(), "tie points");
        assertArrayEquals(MiniJson.doubles(reference.get("transformation")), geo.transformation().orElse(null),
                "transformation");
        var keys = MiniJson.object(reference.get("keys"));
        assertEquals(keys.keySet().stream().map(Integer::valueOf).sorted().toList(), List.copyOf(geo.keys().keySet()),
                "key ids");
        for (var entry : keys.entrySet()) {
            var id = Integer.parseInt(entry.getKey());
            var expected = MiniJson.object(entry.getValue());
            var actual = geo.keys().get(id);
            if (expected.containsKey("shorts")) {
                var values = MiniJson.doubles(expected.get("shorts"));
                var ints = new int[values.length];
                for (var i = 0; i < ints.length; i++) {
                    ints[i] = (int) values[i];
                }
                assertEquals(new GeoTiff.Shorts(ints), actual, "key " + id);
            } else if (expected.containsKey("doubles")) {
                assertEquals(new GeoTiff.Doubles(MiniJson.doubles(expected.get("doubles"))), actual, "key " + id);
            } else {
                assertEquals(new GeoTiff.Text((String) expected.get("text")), actual, "key " + id);
            }
        }
    }

    @Test
    @DisplayName("derives GDAL's geotransform from a pixel scale and tie point, and from a transformation matrix")
    void affineTransform() throws IOException, MediaException, InterruptedException {
        // the geotransforms GDAL reports for these files (gdalinfo; GDAL autotest gcore/tiff_read.py)
        var utm = page(Files.readAllBytes(Conformance.vector("tiff-gdal-byte.tif"))).geoTiff().orElseThrow();
        assertArrayEquals(new double[]{440720, 60, 0, 3751320, 0, -60}, utm.affineTransform().orElseThrow());
        assertEquals(26711, utm.projectedCrs().orElseThrow());
        assertEquals(GeoTiff.MODEL_PROJECTED, utm.modelType().orElseThrow());
        assertEquals(GeoTiff.RASTER_PIXEL_IS_AREA, utm.rasterType().orElseThrow());
        assertEquals("NAD27 / UTM zone 11N", utm.text(GeoTiff.GT_CITATION).orElseThrow());
        var matrix = page(Files.readAllBytes(Conformance.vector("tiff-gdal-geomatrix.tif"))).geoTiff().orElseThrow();
        var affine = matrix.affineTransform().orElseThrow();
        assertArrayEquals(new double[]{1841000, 1.5, -5.0, 1144000, -5.0, -1.5}, affine);
        // the file is PixelIsPoint: GDAL's geotransform (1841001.75, 1.5, -5, 1144003.25, -5, -1.5) moves the
        // origin to the corner of the first pixel, half a pixel up and left of its center
        assertEquals(GeoTiff.RASTER_PIXEL_IS_POINT, matrix.rasterType().orElseThrow());
        assertEquals(1841001.75, affine[0] - 0.5 * affine[1] - 0.5 * affine[2]);
        assertEquals(1144003.25, affine[3] - 0.5 * affine[4] - 0.5 * affine[5]);
        var points = page(Files.readAllBytes(Conformance.vector("tiff-gdal-byte_gcp_pixelispoint.tif"))).geoTiff()
                .orElseThrow();
        assertTrue(points.affineTransform().isEmpty(), "tie points without a scale are ground control points");
        assertEquals(GeoTiff.RASTER_PIXEL_IS_POINT, points.rasterType().orElseThrow());
    }

    @Test
    @DisplayName("a page without GeoTIFF tags has no georeferencing")
    void noGeoTiff() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded, MediaException,
            InterruptedException {
        assertTrue(page(TiffEncoder.encode(TiffEncoderTest.picture(8, 8, false, false, 1))).geoTiff().isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"tiff-gdal-byte.tif", "tiff-gdal-epsg_27563_allgeokeys.tif", "tiff-gdal-geomatrix.tif",
            "tiff-gdal-byte_with_ovr.tif"})
    @DisplayName("lists every directory entry as libtiff's tiffdump lists it")
    void tagsLikeTiffdump(String name) throws IOException, MediaException, InterruptedException {
        LibTiff.assume("tiffdump");
        var file = Files.readAllBytes(Conformance.vector(name));
        var dumped = dump(file).getFirst();
        List<TiffTag> tags;
        try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
            tags = pages.tags(0);
        }
        assertEquals(dumped.size(), tags.size(), "entry count");
        for (var i = 0; i < tags.size(); i++) {
            var tag = tags.get(i);
            var line = dumped.get(i);
            assertEquals(line.number(), tag.number(), "tag of entry " + i);
            assertEquals(line.type(), tag.type().code(), "type of tag " + tag.number());
            assertEquals(line.count(), tag.count(), "count of tag " + tag.number());
            if (tag.type().isInteger()) {
                var values = line.values().split(" ");
                var longs = tag.longs();
                for (var j = 0; j < Math.min(values.length, longs.length); j++) {
                    assertEquals(Long.parseLong(values[j]), longs[j], "value " + j + " of tag " + tag.number());
                }
            }
        }
        var ascii = tags.stream().filter(tag -> tag.number() == 34737).findFirst();
        ascii.ifPresent(tag -> assertTrue(tag.text().endsWith("|"), tag.text()));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"tiff-gdal-byte.tif", "tiff-gdal-epsg_27563_allgeokeys.tif", "tiff-gdal-geomatrix.tif",
            "tiff-gdal-byte_user_defined_geokeys.tif", "tiff-gdal-epsg32631_4979_geotiff1_1.tif"})
    @DisplayName("writes the GeoTIFF tags of a GDAL file back as GDAL wrote them, in both byte orders")
    void rewritesLikeGdal(String name) throws IOException, MediaException.Unsupported, MediaException,
            MediaException.CapacityExceeded, InterruptedException {
        LibTiff.assume("tiffdump");
        var original = Files.readAllBytes(Conformance.vector(name));
        var geo = page(original).geoTiff().orElseThrow();
        var expected = geoLines(dump(original).getFirst());
        for (var bigEndian : new boolean[]{false, true}) {
            var written = TiffEncoder.encode(TiffEncoderTest.picture(20, 20, false, true, 2),
                    TiffEncoderOptions.builder().geoTiff(geo).bigEndian(bigEndian).build());
            assertEquals(geo, page(written).geoTiff().orElseThrow(), "round trip");
            assertEquals(expected, geoLines(dump(written).getFirst()), "tiffdump of the GeoTIFF tags");
        }
    }

    @Test
    @DisplayName("writes keys of every kind in GeoTIFF 1.1's layout, readable back and by libtiff")
    void writesBuiltKeys() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded,
            MediaException, InterruptedException {
        LibTiff.assume("tiffdump");
        var geo = GeoTiff.builder()
                .pixelScale(0.25, 0.25, 0)
                .tiePoint(0, 0, 0, 12.5, 41.75, 0)
                .key(GeoTiff.GT_MODEL_TYPE, GeoTiff.MODEL_GEOGRAPHIC)
                .key(GeoTiff.GT_RASTER_TYPE, GeoTiff.RASTER_PIXEL_IS_AREA)
                .key(GeoTiff.GEODETIC_CRS, 4326)
                .key(GeoTiff.GT_CITATION, "WGS 84")
                .key(GeoTiff.GEODETIC_CITATION, "WGS 84 geographic")
                .key(GeoTiff.ELLIPSOID_SEMI_MAJOR_AXIS, 6378137.0)
                .key(GeoTiff.ELLIPSOID_INV_FLATTENING, 298.257223563)
                .key(4500, 7, 8, 9)
                .build();
        var written = TiffEncoder.encode(TiffEncoderTest.picture(16, 16, false, false, 3),
                TiffEncoderOptions.builder().geoTiff(geo).build());
        assertEquals(geo, page(written).geoTiff().orElseThrow());
        var lines = geoLines(dump(written).getFirst());
        // version 1.1.1, 8 keys; the three shorts of key 4500 follow the 36 shorts of the header and entries
        assertEquals("1 1 1 8 1024 0 1 2 1025 0 1 1 1026 34737 7 0 2048 0 1 4326 2049 34737 18 7 2057 34736 1 0"
                + " 2059 34736 1 1 4500 34735 3 36 7 8 9", lines.get(34735));
        assertEquals("WGS 84|WGS 84 geographic|\\0", lines.get(34737));
        assertEquals("6.37814e+06 298.257", lines.get(34736));
    }

    @Test
    @DisplayName("writes extra entries of any type, refuses the encoder's own tags and BigTIFF types in classic files")
    void extraTags() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
        LibTiff.assume("tiffdump");
        var nodata = TiffTag.ofAscii(42113, "255");
        var signed = TiffTag.ofIntegers(65000, TiffTag.Type.SSHORT, -5, 7);
        var fraction = TiffTag.ofRationals(65001, TiffTag.Type.SRATIONAL, -1, 3);
        var wide = TiffTag.ofIntegers(65002, TiffTag.Type.LONG8, 1L << 40);
        var bytes = TiffTag.ofBytes(65003, TiffTag.Type.UNDEFINED, new byte[]{1, 2, 3, 4, 5});
        var options = TiffEncoderOptions.builder().tag(nodata).tag(signed).tag(fraction).tag(bytes);
        var picture = TiffEncoderTest.picture(8, 8, false, false, 4);
        for (var bigEndian : new boolean[]{false, true}) {
            var file = TiffEncoder.encode(picture, options.bigEndian(bigEndian).build());
            try (var pages = TiffDecoder.openPages(MediaSource.of(file))) {
                var tags = pages.tags(0);
                assertTrue(tags.containsAll(List.of(nodata, signed, fraction, bytes)), tags.toString());
            }
            var lines = lines(dump(file).getFirst());
            assertEquals("255\\0", lines.get(42113));
            assertEquals("-5 7", lines.get(65000));
        }
        var big = TiffEncoder.encode(picture, options.tag(wide).bigTiff(true).build());
        try (var pages = TiffDecoder.openPages(MediaSource.of(big))) {
            assertTrue(pages.tags(0).contains(wide));
            assertArrayEquals(new long[]{1L << 40}, pages.tags(0).stream().filter(tag -> tag.number() == 65002)
                    .findFirst().orElseThrow().longs());
        }
        assertEquals("1099511627776", lines(dump(big).getFirst()).get(65002));
        var classic = options.tag(wide).bigTiff(false).build();
        assertThrows(IllegalArgumentException.class, () -> TiffEncoder.encode(picture, classic));
        assertThrows(IllegalArgumentException.class,
                () -> TiffEncoderOptions.builder().tag(TiffTag.ofIntegers(256, TiffTag.Type.LONG, 5)));
        assertThrows(IllegalArgumentException.class,
                () -> TiffEncoderOptions.builder().tag(TiffTag.ofIntegers(34735, TiffTag.Type.SHORT, 1)));
        assertThrows(IllegalArgumentException.class, () -> TiffTag.ofIntegers(1, TiffTag.Type.SHORT, 65536));
        assertThrows(IllegalArgumentException.class, () -> TiffTag.ofIntegers(1, TiffTag.Type.IFD, 8));
        assertEquals(-1.0 / 3, fraction.doubles()[0]);
    }

    @Test
    @DisplayName("refuses GeoTIFF values the tags cannot hold")
    void refusals() {
        assertThrows(IllegalArgumentException.class, () -> GeoTiff.builder().key(1026, "a|b"));
        assertThrows(IllegalArgumentException.class, () -> GeoTiff.builder().key(0, 1));
        assertThrows(IllegalArgumentException.class, () -> GeoTiff.builder().key(1024, 70000));
        assertThrows(IllegalArgumentException.class, () -> GeoTiff.builder().transformation(new double[6]));
        assertThrows(IllegalStateException.class,
                () -> GeoTiff.builder().pixelScale(1, 1, 0).transformation(new double[16]).build());
    }

    @Test
    @DisplayName("leaves out damaged GeoTIFF values instead of failing the page")
    void damaged() throws IOException, MediaException, InterruptedException {
        // a key directory whose entries point past the double and ASCII parameters, and a short pixel scale
        var file = TiffFiles.of(4, 4, 1, 8)
                .data(new byte[16])
                .doubles(33550, 2, 3)
                .tag(34735, 1, 1, 0, 3, 1024, 0, 1, 1, 2057, 34736, 1, 5, 1026, 34737, 10, 0)
                .doubles(34736, 1)
                .bytes();
        var geo = page(file).geoTiff().orElseThrow();
        assertEquals(Map.of(1024, new GeoTiff.Shorts(new int[]{1})), geo.keys());
        assertArrayEquals(new double[]{2, 3, 0}, geo.pixelScale().orElseThrow());
    }

    private record DumpEntry(int number, int type, int count, String values) {
    }

    private static Map<Integer, String> lines(List<DumpEntry> entries) {
        var map = new java.util.TreeMap<Integer, String>();
        for (var entry : entries) {
            map.put(entry.number(), entry.values());
        }
        return map;
    }

    private static Map<Integer, String> geoLines(List<DumpEntry> entries) {
        var map = lines(entries);
        map.keySet().removeIf(number -> !GeoTiff.isGeoTiffTag(number));
        return map;
    }

    /** Runs tiffdump, returning the entries of each directory. */
    private static List<List<DumpEntry>> dump(byte[] file) throws IOException {
        var output = new String(LibTiff.run("tiffdump", List.of("-m", "4096", LibTiff.write("dump.tif", file).toString())),
                StandardCharsets.ISO_8859_1);
        var directories = new ArrayList<List<DumpEntry>>();
        for (var line : output.split("\r?\n")) {
            if (line.startsWith("Directory ")) {
                directories.add(new ArrayList<>());
                continue;
            }
            var matcher = DUMP_ENTRY.matcher(line);
            if (matcher.matches() && !directories.isEmpty()) {
                var number = Integer.parseInt(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
                directories.getLast().add(new DumpEntry(number, Integer.parseInt(matcher.group(3)),
                        Integer.parseInt(matcher.group(4)), matcher.group(5)));
            }
        }
        return directories;
    }
}

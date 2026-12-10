package com.github.auties00.smalt.video.hevc;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.video.hevc.internal.HevcDecoderEngine;
import com.github.auties00.smalt.video.hevc.internal.HevcFrame;
import com.github.auties00.smalt.video.hevc.internal.HevcVps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Decodes the conformance bitstreams of the JCT-3V 3D-HEVC suite (ITU-T H.265.1): the texture
 * streams ({@code 3DHC_T_*}), three texture views with their depth views, the dependent texture views
 * coded with inter-view motion prediction (with sub-block partitions in {@code 3DHC_T_B}), advanced
 * residual prediction ({@code 3DHC_T_A}), illumination compensation ({@code 3DHC_T_C}) and all of them
 * combined ({@code 3DHC_T_D}, and {@code 3DHC_T_E} without depth views); the depth dependent texture
 * streams ({@code 3DHC_DT_*}), with the disparity vectors of {@code depth_ref_enabled_flag} (which the
 * reference decoder refines only with depth-based block partitioning, {@code 3DHC_DT_A}), view synthesis
 * prediction ({@code 3DHC_DT_B}), depth-based block partitioning ({@code 3DHC_DT_C}) and all of them
 * ({@code 3DHC_DT_D}); and the depth coding streams ({@code 3DHC_TD_*}), with the texture merging
 * candidate and its sub-block partitions ({@code 3DHC_TD_A}, {@code 3DHC_TD_B}), the wedgelet and contour
 * intra modes, the DC coding of intra and inter coding units with the depth look-up tables, the intra
 * skip modes and, in {@code 3DHC_TD_C}, every texture and depth tool on two views
 * ({@code 3DHC_TD_D} and {@code 3DHC_TD_E} in random access and all-intra configurations). Every layer
 * of every stream must match the reference decoder: the MD5 of each output picture (luma and chroma, a
 * depth picture's chroma mid-gray 4:2:0 planes) against the per-picture MD5s of the output of the
 * 3D-HEVC reference decoder HTM-16.3 kept with the test ({@code threeD/frame-md5.txt}, written by
 * {@code tools/testdata/hevc-3d/frame-md5.py}, whose whole-layer MD5s equal those the archives ship),
 * and the MD5 of each layer's whole output against the archive's. The common test streams
 * ({@code 3DHC_C_*}) and the depth coding streams of the H.265.1 (10/2018) set ({@code 3DHC_D1_*}: wedgelet and
 * contour modes, segment-wise DC coding and depth look-up tables; {@code 3DHC_D2_*}: inter-view motion prediction
 * for depth) have no per-picture list yet (key {@code -} in the manifest): their layers are checked against the
 * whole-layer MD5s of the archive only. Each archive is read from the hosted test data by {@link Conformance#vector}.
 */
@DisplayName("HEVC 3D conformance bitstreams (ITU-T H.265.1, 3D-HEVC)")
class Hevc3dConformanceTest {
    /**
     * Name | key in the per-picture MD5 list | bitstream entry.
     */
    private static final String MANIFEST = """
            3DHC_T_A_Qualcomm_3|A|3DHC_T_A_Qualcomm_3/3DHC_T_A.bit
            3DHC_T_B_MediaTek_3|B|3DHC_T_B_MediaTek_3/3DHC_T_B.bit
            3DHC_T_C_Sharp_3|C|3DHC_T_C_Sharp_3/3DHC_T_C.bit
            3DHC_T_D_Sharp_3|D|3DHC_T_D_Sharp_3/3DHC_T_D.bit
            3DHC_T_E_HHI_3|E|3DHC_T_E.bit
            3DHC_DT_A_MediaTek_3|DA|3DHC_DT_A.bit
            3DHC_DT_B_NTT_3|DB|3DHC_DT_B.bit
            3DHC_DT_C_Hisilicon_3|DC|3DHC_DT_C.bit
            3DHC_DT_D_NTT_3|DD|3DHC_DT_D.bit
            3DHC_TD_A_Qualcomm_3|TA|3DHC_TD_A_Qualcomm_3/3DHC_TD_A.bit
            3DHC_TD_B_MediaTek_3|TB|3DHC_TD_B_MediaTek_3/3DHC_TD_B.bit
            3DHC_TD_C_MediaTek_3|TC|3DHC_TD_C.bit
            3DHC_TD_D_HHI_3|TD|3DHC_TD_D.bit
            3DHC_TD_E_HHI_3|TE|3DHC_TD_E.bit
            3DHC_C_A_HHI_3|-|3DHC_C_A.bit
            3DHC_C_B_HHI_3|-|3DHC_C_B.bit
            3DHC_C_C_Sharp_3|-|3DHC_C_C_Sharp_3/3DHC_C_C.bit
            3DHC_D1_A_HHI_3|-|3DHC_D1_A.bit
            3DHC_D1_B_HHI_3|-|3DHC_D1_B.bit
            3DHC_D1_C_RWTH_3|-|3DHC_D1_C.bit
            3DHC_D1_D_RWTH_3|-|3DHC_D1_D.bit
            3DHC_D1_E_MediaTek_3|-|3DHC_D1_E_MediaTek_3/3DHC_D1_E.bit
            3DHC_D1_F_MediaTek_3|-|3DHC_D1_F_MediaTek_3/3DHC_D1_F.bit
            3DHC_D1_G_Hisilicon_3|-|3DHC_D1_G.bin
            3DHC_D1_H_Hisilicon_3|-|3DHC_D1_H.bit
            3DHC_D2_A_Samsung_3|-|3DHC_D2_A.bit
            3DHC_D2_B_LGE_3|-|3DHC_D2_B.bit
            """;

    record Vector(String name, String key, String bitstream) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Vector> vectors() {
        var result = new ArrayList<Vector>();
        for (var line : MANIFEST.strip().split("\n")) {
            var parts = line.strip().split("\\|");
            result.add(new Vector(parts[0], parts[1], parts[2]));
        }
        return result;
    }

    static ZipFile archive(Vector vector) throws IOException {
        var file = Conformance.vector("hevc-3dhevc-" + vector.name() + ".zip");
        return new ZipFile(file.toFile());
    }

    static byte[] stream(Vector vector) throws IOException {
        try (var zip = archive(vector)) {
            return HevcMultilayerConformanceTest.entry(zip, vector.bitstream());
        }
    }

    /**
     * Returns the reference decoder's per-picture MD5s of a vector, by layer, in output order.
     */
    static Map<Integer, List<String>> expectedPictures(Vector vector) throws IOException {
        var result = new TreeMap<Integer, List<String>>();
        try (var in = Hevc3dConformanceTest.class.getResourceAsStream("threeD/frame-md5.txt")) {
            if (in == null) {
                throw new AssertionError("missing threeD/frame-md5.txt");
            }
            for (var line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).split("\\R")) {
                var parts = line.strip().split(" ");
                if (parts.length == 4 && parts[0].equals(vector.key())) {
                    result.computeIfAbsent(Integer.parseInt(parts[1]), _ -> new ArrayList<>()).add(parts[3]);
                }
            }
        }
        return result;
    }

    private static final Pattern YUV_MD5 = Pattern.compile("^([0-9a-fA-F]{32})\\s+\\*?\\S*_(\\d+)(?:\\.yuv)?\\s*$");

    /**
     * Returns the MD5 of each layer's whole output that the archive ships, by layer identifier.
     */
    static Map<Integer, String> expectedLayers(Vector vector) throws IOException {
        var result = new TreeMap<Integer, String>();
        try (var zip = archive(vector)) {
            for (var entry : zip.stream().toList()) {
                if (!entry.getName().endsWith(".md5")) {
                    continue;
                }
                var text = new String(HevcMultilayerConformanceTest.entry(zip, entry.getName()), StandardCharsets.US_ASCII);
                for (var line : text.split("\\R")) {
                    var matcher = YUV_MD5.matcher(line.strip());
                    if (matcher.find()) {
                        result.put(Integer.parseInt(matcher.group(2)), matcher.group(1).toLowerCase());
                    }
                }
            }
        }
        return result;
    }

    /**
     * Decodes a stream with the engine for an output layer set and returns the MD5 of every output
     * picture by layer, in output order.
     */
    static Map<Integer, List<String>> decodePictures(byte[] stream, int ols, int threads,
                                                     Map<Integer, MessageDigest> whole) {
        return decodePictures(stream, ols, threads, whole, null, null);
    }

    static Map<Integer, List<String>> decodePictures(byte[] stream, int ols, int threads,
                                                     Map<Integer, MessageDigest> whole,
                                                     Map<Integer, List<String>> expected, String name) {
        var result = new TreeMap<Integer, List<String>>();
        var dumped = new TreeMap<Integer, Integer>();
        var engine = new HevcDecoderEngine(MediaLimits.DEFAULT, true, threads, ols, false, frame -> {
            var planes = planes(frame);
            var digest = HevcTestStreams.md5();
            for (var plane : planes) {
                digest.update(plane);
            }
            var hash = HexFormat.of().formatHex(digest.digest());
            var list = result.computeIfAbsent(frame.layerId, _ -> new ArrayList<>());
            if (expected != null) {
                var wanted = expected.getOrDefault(frame.layerId, List.of());
                var index = list.size();
                if ((index >= wanted.size() || !wanted.get(index).equals(hash)) && dumped.merge(frame.layerId, 1, Integer::sum) <= 2) {
                    dump(name + "_L" + frame.layerId + "_" + index + "_poc" + frame.outputPoc, planes, frame);
                }
            }
            list.add(hash);
            if (whole != null) {
                var layer = whole.computeIfAbsent(frame.layerId, _ -> HevcTestStreams.md5());
                for (var plane : planes) {
                    layer.update(plane);
                }
            }
        });
        try {
            for (var nal : HevcTestStreams.nalUnits(stream)) {
                engine.decodeNal(nal, 0, nal.length);
            }
            engine.flush();
        } finally {
            engine.close();
        }
        return result;
    }

    @org.junit.jupiter.api.Test
    @DisplayName("the depth views are output as depth layers and the texture views as primary views")
    void layerTypes() throws IOException {
        var vector = vectors().getFirst();
        var stream = stream(vector);
        var vps = HevcMultilayerConformanceTest.vps(stream);
        var types = new TreeMap<Integer, com.github.auties00.smalt.video.VideoLayer>();
        var ols = 0;
        var most = 0;
        for (var i = 0; i < vps.numOutputLayerSets(); i++) {
            var outputs = 0;
            for (var flag : vps.outputLayerFlag[i]) {
                outputs += flag ? 1 : 0;
            }
            if (outputs > most) {
                most = outputs;
                ols = i;
            }
        }
        try (var decoder = new HevcDecoder(HevcTestStreams.track(), HevcMultilayerConformanceTest.options(ols, 1))) {
            java.util.function.Consumer<com.github.auties00.smalt.video.VideoFrame> sink = frame ->
                    frame.sideData().layer().ifPresent(layer -> types.put(layer.id(), layer));
            for (var nal : HevcTestStreams.splitAnnexB(stream)) {
                decoder.decode(HevcTestStreams.packet(nal), sink);
            }
            decoder.flush(sink);
        }
        assertEquals(List.of(0, 1, 2, 3, 4, 5), List.copyOf(types.keySet()));
        for (var layer : types.values()) {
            var depth = vps.depthLayer[layer.id()];
            assertEquals(depth ? com.github.auties00.smalt.video.VideoLayer.Type.DEPTH
                    : com.github.auties00.smalt.video.VideoLayer.Type.PRIMARY, layer.type(), "layer " + layer.id());
            assertEquals(vps.viewId[layer.id()], layer.viewId(), "view of layer " + layer.id());
        }
    }

    /**
     * Writes the planes and the motion of a mismatching picture where the CI uploads them.
     */
    static void dump(String name, byte[][] planes, HevcFrame frame) {
        try {
            var directory = java.nio.file.Path.of("target", "media-fixtures", "threeD");
            java.nio.file.Files.createDirectories(directory);
            try (var out = java.nio.file.Files.newOutputStream(directory.resolve(name + ".yuv"))) {
                for (var plane : planes) {
                    out.write(plane);
                }
            }
            var motion = java.nio.ByteBuffer.allocate(frame.mv0.length * 10).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (var i = 0; i < frame.mv0.length; i++) {
                motion.putInt(frame.mv0[i]).putInt(frame.mv1[i]).put(frame.ref0[i]).put(frame.ref1[i]);
            }
            java.nio.file.Files.write(directory.resolve(name + ".mv"), motion.array());
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    /**
     * Returns the 8-bit planes of a decoded picture, a monochrome picture's chroma as mid-gray
     * 4:2:0 planes.
     */
    static byte[][] planes(HevcFrame frame) {
        var y = Arrays.copyOf(frame.y8, frame.width * frame.height);
        if (frame.cb8 == null) {
            var gray = new byte[((frame.width + 1) / 2) * ((frame.height + 1) / 2)];
            Arrays.fill(gray, (byte) 128);
            return new byte[][]{y, gray, gray};
        }
        var chroma = frame.chromaWidth * frame.chromaHeight;
        return new byte[][]{y, Arrays.copyOf(frame.cb8, chroma), Arrays.copyOf(frame.cr8, chroma)};
    }

    /**
     * Returns, for each layer, an output layer set that outputs it: the last set naming the layer.
     */
    static Map<Integer, Integer> outputLayerSets(HevcVps vps, Iterable<Integer> layers) {
        var result = new LinkedHashMap<Integer, Integer>();
        for (var layer : layers) {
            for (var ols = vps.numOutputLayerSets() - 1; ols >= 0; ols--) {
                var list = vps.layerSetLayerIdList[vps.olsIdxToLsIdx[ols]];
                var found = false;
                for (var j = 0; j < list.length; j++) {
                    if (list[j] == layer && vps.outputLayerFlag[ols][j]) {
                        found = true;
                        break;
                    }
                }
                if (found) {
                    result.put(layer, ols);
                    break;
                }
            }
        }
        return result;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    @DisplayName("every picture of every layer matches the reference decoder")
    void pictures(Vector vector) throws IOException {
        assertPictures(vector, 1);
    }

    static Stream<Vector> threadedVectors() {
        return vectors().stream().filter(vector -> vector.key().equals("D") || vector.key().equals("E")
                || vector.key().equals("DD") || vector.key().equals("TC"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("threadedVectors")
    @DisplayName("decodes every layer bit-exactly on several threads")
    void picturesThreaded(Vector vector) throws IOException {
        assertPictures(vector, 4);
    }

    static void assertPictures(Vector vector, int threads) throws IOException {
        var stream = stream(vector);
        var listed = !vector.key().equals("-");
        var layers = expectedLayers(vector);
        assertFalse(layers.isEmpty(), "the archive gives layer MD5s");
        var expected = listed ? expectedPictures(vector) : null;
        if (listed) {
            assertFalse(expected.isEmpty(), "the list gives picture MD5s");
            assertEquals(layers.keySet(), expected.keySet(), "the archive and the list name the same layers");
        }
        var vps = HevcMultilayerConformanceTest.vps(stream);
        var sets = outputLayerSets(vps, layers.keySet());
        assertEquals(layers.keySet(), sets.keySet(), "an output layer set outputs every layer");
        var decoded = new TreeMap<Integer, List<String>>();
        var whole = new TreeMap<Integer, String>();
        for (var ols : new java.util.TreeSet<>(sets.values()).descendingSet()) {
            var digests = new TreeMap<Integer, MessageDigest>();
            Map<Integer, List<String>> output;
            try {
                output = decodePictures(stream, ols, threads, digests, expected, vector.key() + "_t" + threads + "_ols" + ols);
            } catch (MediaException exception) {
                throw new AssertionError(vector + " OLS " + ols + ": " + exception.getMessage(), exception);
            }
            for (var entry : output.entrySet()) {
                if (!decoded.containsKey(entry.getKey()) && sets.get(entry.getKey()) == ols) {
                    decoded.put(entry.getKey(), entry.getValue());
                    whole.put(entry.getKey(), HexFormat.of().formatHex(digests.get(entry.getKey()).digest()));
                }
            }
        }
        var mismatches = new StringBuilder();
        for (var entry : (listed ? expected : Map.<Integer, List<String>>of()).entrySet()) {
            var layer = entry.getKey();
            var actual = decoded.getOrDefault(layer, List.of());
            var wanted = entry.getValue();
            var bad = new ArrayList<Integer>();
            for (var i = 0; i < Math.max(actual.size(), wanted.size()); i++) {
                if (i >= actual.size() || i >= wanted.size() || !actual.get(i).equals(wanted.get(i))) {
                    bad.add(i);
                }
            }
            if (!bad.isEmpty()) {
                mismatches.append(" layer ").append(layer).append(": ").append(bad.size()).append(" of ")
                        .append(wanted.size()).append(" pictures differ, first ").append(bad.subList(0, Math.min(8, bad.size())))
                        .append(" (").append(actual.size()).append(" output);");
            }
        }
        if (!mismatches.isEmpty()) {
            fail(vector + " on " + threads + " threads:" + mismatches);
        }
        assertEquals(layers, whole, vector + " per-layer MD5s");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    @DisplayName("the default output layer set decodes the base texture view alone")
    void baseLayer(Vector vector) throws IOException {
        var stream = stream(vector);
        var whole = new TreeMap<Integer, MessageDigest>();
        var output = decodePictures(stream, 0, 1, whole);
        assertEquals(List.of(0), List.copyOf(output.keySet()), "only the base layer is output");
        assertTrue(output.get(0).size() > 1);
        if (vector.key().equals("-")) {
            assertEquals(expectedLayers(vector).get(0), HexFormat.of().formatHex(whole.get(0).digest()),
                    vector + " base layer MD5");
        } else {
            assertEquals(expectedPictures(vector).get(0), output.get(0), vector + " base layer pictures");
        }
    }
}

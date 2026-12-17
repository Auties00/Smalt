package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1EncTesting;
import com.github.auties00.smalt.video.av1.internal.encoder.StillTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the light field encoder of the large scale tile use case: a camera array's views, crops of one picture
 * shifted by a few samples per camera, coded as tiles of two anchor frames. The module's large scale tile decoding,
 * which {@code Av1LargeScaleTileTest} checks against libaom's light field decoder, decodes every tile list to tiles
 * close to the views; and the tiles of a whole view, written after the anchor frame and the camera frame header as
 * an ordinary tile group, decode with dav1d and libaom (through ffmpeg) to exactly the tiles of the tile list.
 */
class Av1LargeScaleTileEncoderTest {
    private static final int WIDTH = 256;

    private static final int HEIGHT = 128;

    private static final int ACROSS = 4;

    private static final int DOWN = 2;

    private static final int STEP = 6;

    /** The view of camera {@code index}: a crop of foreman shifted by STEP samples per camera. */
    private static Picture view(int index, ChromaFormat format, int depth) throws IOException {
        var layout = switch (format) {
            case YUV420 -> SequenceHeader.LAYOUT_I420;
            case YUV422 -> SequenceHeader.LAYOUT_I422;
            case MONOCHROME -> SequenceHeader.LAYOUT_I400;
            default -> SequenceHeader.LAYOUT_I444;
        };
        var source = StillTesting.convert(StillTesting.foreman(0), layout, depth);
        var u = index % ACROSS;
        var v = index / ACROSS;
        Picture picture = depth == 8 ? YuvPicture.allocate(WIDTH, HEIGHT, format, false, ColorInfo.BT709_LIMITED)
                : Yuv16Picture.allocate(WIDTH, HEIGHT, format, depth, false, ColorInfo.BT709_LIMITED);
        for (var p = 0; p < source.planeCount(); p++) {
            var ssx = p == 0 || layout == SequenceHeader.LAYOUT_I444 ? 0 : 1;
            var ssy = p == 0 || layout != SequenceHeader.LAYOUT_I420 ? 0 : 1;
            var w = WIDTH >> ssx;
            var h = HEIGHT >> ssy;
            var x0 = (u * STEP) >> ssx;
            var y0 = (v * STEP) >> ssy;
            for (var y = 0; y < h; y++) {
                for (var x = 0; x < w; x++) {
                    var sample = source.data()[p][(y0 + y) * source.strides()[p] + x0 + x];
                    switch (picture) {
                        case YuvPicture yuv -> (p == 0 ? yuv.y() : p == 1 ? yuv.u() : yuv.v())[y * (p == 0
                                ? yuv.yStride() : yuv.uvStride()) + x] = (byte) sample;
                        case Yuv16Picture yuv -> (p == 0 ? yuv.y() : p == 1 ? yuv.u() : yuv.v())[y * (p == 0
                                ? yuv.yStride() : yuv.uvStride()) + x] = sample;
                        default -> throw new AssertionError();
                    }
                }
            }
        }
        return picture;
    }

    private static int sample(Picture picture, int plane, int x, int y) {
        return StillTesting.sample(picture, plane, x, y);
    }

    /** Returns the PSNR of a tile of an output frame against the same-sized tile of a view. */
    private static double tilePsnr(Picture output, int outX, int outY, Picture view, int viewX, int viewY,
                                   ChromaFormat format, int depth) {
        long sse = 0;
        long n = 0;
        var planes = format == ChromaFormat.MONOCHROME ? 1 : 3;
        for (var p = 0; p < planes; p++) {
            var ssx = p == 0 || format == ChromaFormat.YUV444 ? 0 : 1;
            var ssy = p == 0 || format != ChromaFormat.YUV420 ? 0 : 1;
            for (var y = 0; y < 64 >> ssy; y++) {
                for (var x = 0; x < 64 >> ssx; x++) {
                    var d = sample(output, p, (outX >> ssx) + x, (outY >> ssy) + y)
                            - sample(view, p, (viewX >> ssx) + x, (viewY >> ssy) + y);
                    sse += (long) d * d;
                    n++;
                }
            }
        }
        var max = (1 << depth) - 1.0;
        return sse == 0 ? 99 : 10 * Math.log10(max * max * n / sse);
    }

    /** The OBUs of a low-overhead temporal unit, by type and payload. */
    private record Unit(int type, byte[] payload, byte[] whole) {
    }

    private static List<Unit> obus(byte[] data) {
        var out = new ArrayList<Unit>();
        var pos = 0;
        while (pos < data.length) {
            var start = pos;
            var header = data[pos++] & 0xFF;
            if ((header & 4) != 0) {
                pos++;
            }
            long size = 0;
            for (var shift = 0; ; shift += 7) {
                var b = data[pos++] & 0xFF;
                size |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            out.add(new Unit((header >> 3) & 15, Arrays.copyOfRange(data, pos, pos + (int) size),
                    Arrays.copyOfRange(data, start, pos + (int) size)));
            pos += (int) size;
        }
        return out;
    }

    /** Returns the coded tiles of a tile list OBU payload, in order. */
    private static List<byte[]> tileData(byte[] list) {
        var count = ((list[2] & 0xFF) << 8 | (list[3] & 0xFF)) + 1;
        var out = new ArrayList<byte[]>();
        var pos = 4;
        for (var i = 0; i < count; i++) {
            var size = ((list[pos + 3] & 0xFF) << 8 | (list[pos + 4] & 0xFF)) + 1;
            pos += 5;
            out.add(Arrays.copyOfRange(list, pos, pos + size));
            pos += size;
        }
        assertEquals(list.length, pos, "tile list size");
        return out;
    }

    private static Picture copy(Picture picture) {
        return Av1EncoderPictureFormatTest.copy(picture);
    }

    @ParameterizedTest(name = "{0} {1}-bit")
    @CsvSource({"YUV420, 8", "YUV444, 10", "MONOCHROME, 8", "YUV422, 12"})
    @DisplayName("tile lists decode to the views, and whole views to dav1d's and libaom's decoding of their tiles")
    void lightField(ChromaFormat format, int depth) throws Exception {
        var options = Av1EncoderOptions.forIntraOnly(70).toBuilder().pictureFormat(format, depth).tileColumnsLog2(2)
                .tileRowsLog2(1).build();
        var views = new ArrayList<Picture>();
        for (var i = 0; i < ACROSS * DOWN; i++) {
            views.add(view(i, format, depth));
        }
        int[][] anchors = {{0}, {5}};
        // camera, anchor, row, column
        int[][][] lists = {
                {{2, 1, 0, 0}, {2, 1, 0, 1}, {2, 1, 0, 2}, {2, 1, 0, 3}, {2, 1, 1, 0}, {2, 1, 1, 1}, {2, 1, 1, 2},
                        {2, 1, 1, 3}},
                {{1, 0, 0, 0}, {3, 1, 1, 2}, {6, 1, 0, 3}, {6, 1, 0, 3}, {7, 0, 1, 1}},
                {{4, 0, 0, 0}, {4, 0, 0, 1}, {4, 0, 0, 2}, {4, 0, 0, 3}, {4, 0, 1, 0}, {4, 0, 1, 1}, {4, 0, 1, 2},
                        {4, 0, 1, 3}},
        };
        int[][] outputs = {{4, 2}, {3, 2}, {4, 2}};
        var anchorPackets = new ArrayList<Packet>();
        var listPackets = new ArrayList<Packet>();
        try (var encoder = new Av1LargeScaleTileEncoder(WIDTH, HEIGHT, options)) {
            assertEquals(4, encoder.tileColumns());
            assertEquals(2, encoder.tileRows());
            for (var anchor : anchors) {
                anchorPackets.add(encoder.encodeAnchor(views.get(anchor[0])));
            }
            for (var l = 0; l < lists.length; l++) {
                var tiles = new ArrayList<Av1LargeScaleTileEncoder.Tile>();
                for (var e : lists[l]) {
                    tiles.add(new Av1LargeScaleTileEncoder.Tile(views.get(e[0]), e[1], e[2], e[3]));
                }
                listPackets.add(encoder.encodeTileList(outputs[l][0], outputs[l][1], tiles));
            }
        }
        assertTrue(anchorPackets.stream().allMatch(Packet::keyframe));
        assertTrue(listPackets.stream().noneMatch(Packet::keyframe));
        var first = obus(listPackets.getFirst().data());
        assertEquals(List.of(Obu.OBU_TD, Obu.OBU_FRAME_HDR, Obu.OBU_TILE_LIST), first.stream().map(Unit::type).toList());
        for (var i = 1; i < listPackets.size(); i++) {
            assertEquals(List.of(Obu.OBU_TD, Obu.OBU_TILE_LIST),
                    obus(listPackets.get(i).data()).stream().map(Unit::type).toList(), "tile list " + i);
        }
        var track = VideoTrack.builder().id(0).codec(Codec.AV1).timeBase(new Rational(1, 90_000)).width(WIDTH)
                .height(HEIGHT).build();
        var decodedAnchors = new ArrayList<Picture>();
        var outputFrames = new ArrayList<Picture>();
        try (var decoder = new Av1Decoder(track, Av1DecoderOptions.builder().highBitDepth(true).threads(1).build())) {
            for (var packet : anchorPackets) {
                Codecs.decode(decoder, packet, frame -> decodedAnchors.add(copy(frame.picture())));
            }
            Codecs.finish(decoder, frame -> decodedAnchors.add(copy(frame.picture())));
            assertEquals(anchors.length, decodedAnchors.size(), "anchor frames");
            decoder.setAnchorFrames(decodedAnchors);
            for (var packet : listPackets) {
                Codecs.decode(decoder, packet, frame -> outputFrames.add(copy(frame.picture())));
            }
            Codecs.finish(decoder, frame -> outputFrames.add(copy(frame.picture())));
        }
        assertEquals(lists.length, outputFrames.size(), "one output frame per tile list");
        for (var l = 0; l < lists.length; l++) {
            var output = outputFrames.get(l);
            assertEquals(outputs[l][0] * 64, output.width(), "tile list " + l + " width");
            assertEquals(outputs[l][1] * 64, output.height(), "tile list " + l + " height");
            for (var t = 0; t < lists[l].length; t++) {
                var e = lists[l][t];
                var psnr = tilePsnr(output, 64 * (t % outputs[l][0]), 64 * (t / outputs[l][0]), views.get(e[0]),
                        64 * e[3], 64 * e[2], format, depth);
                assertTrue(psnr > 32, "tile list " + l + " tile " + t + " psnr " + psnr);
            }
        }
        Skip.unless(Oracle.find(Oracle.Tool.FFMPEG).isPresent(), "oracle:ffmpeg", "ffmpeg not available");
        var header = first.get(1).whole();
        for (var l : new int[]{0, 2}) {
            var tiles = tileData(obus(listPackets.get(l).data()).getLast().payload());
            var group = new ByteArrayOutputStream();
            group.write(0);
            for (var i = 0; i < tiles.size(); i++) {
                if (i < tiles.size() - 1) {
                    var v = tiles.get(i).length - 1;
                    for (var k = 0; k < 4; k++) {
                        group.write(v >>> (8 * k));
                    }
                }
                group.writeBytes(tiles.get(i));
            }
            var unit = new ByteArrayOutputStream();
            unit.write(Obu.OBU_TD << 3 | 2);
            unit.write(0);
            unit.writeBytes(header);
            var payload = group.toByteArray();
            unit.write(Obu.OBU_TILE_GRP << 3 | 2);
            for (long v = payload.length; ; ) {
                var b = (int) (v & 0x7F);
                v >>>= 7;
                unit.write(v != 0 ? b | 0x80 : b);
                if (v == 0) {
                    break;
                }
            }
            unit.writeBytes(payload);
            var anchor = lists[l][0][1];
            var file = Scratch.directory("av1-lightfield-encoder").resolve(format + "-" + depth + "-" + l + ".ivf");
            Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, List.of(anchorPackets.get(anchor).data(),
                    unit.toByteArray())));
            var anchorBytes = Av1EncoderPictureFormatTest.raw(decodedAnchors.get(anchor));
            var tilesBytes = Av1EncoderPictureFormatTest.raw(outputFrames.get(l));
            for (var decoder : List.of("libdav1d", "libaom-av1")) {
                var reference = Oracle.decodeVideo(file, List.of("-c:v", decoder),
                        Av1EncoderPictureFormatTest.pixelFormat(format, depth), 0);
                assertEquals(anchorBytes.length + tilesBytes.length, reference.length, decoder + " output size");
                assertArrayEquals(anchorBytes, Arrays.copyOf(reference, anchorBytes.length), decoder + " anchor frame");
                assertArrayEquals(tilesBytes, Arrays.copyOfRange(reference, anchorBytes.length, reference.length),
                        decoder + " decoding of the view's tiles, tile list " + l);
            }
        }
    }

    @Test
    @DisplayName("a tile beyond the 64 KiB of a list entry is CapacityExceeded, and the encoder goes on")
    void tileTooLarge() throws Exception {
        var options = Av1EncoderOptions.forIntraOnly(100).toBuilder().pictureFormat(ChromaFormat.YUV444, 8).build();
        var flat = YuvPicture.allocate(256, 256, ChromaFormat.YUV444, false, options.color());
        var noise = YuvPicture.allocate(256, 256, ChromaFormat.YUV444, false, options.color());
        var random = new java.util.SplittableRandom(5);
        for (var plane : List.of(noise.y(), noise.u(), noise.v())) {
            random.nextBytes(plane);
        }
        try (var encoder = new Av1LargeScaleTileEncoder(256, 256, options);
             var plain = new Av1LargeScaleTileEncoder(256, 256, options)) {
            assertArrayEquals(plain.encodeAnchor(flat).data(), encoder.encodeAnchor(flat).data());
            assertThrows(MediaException.CapacityExceeded.class, () -> encoder.encodeTileList(1, 1,
                    List.of(new Av1LargeScaleTileEncoder.Tile(noise, 0, 0, 0))));
            var tiles = List.of(new Av1LargeScaleTileEncoder.Tile(flat, 0, 0, 0));
            assertArrayEquals(plain.encodeTileList(1, 1, tiles).data(), encoder.encodeTileList(1, 1, tiles).data());
        }
    }

    @Test
    @DisplayName("rejects tile layouts of unequal tiles, missing anchors and out-of-range tile lists")
    void rejections() throws Exception {
        var options = Av1EncoderOptions.forIntraOnly(70).toBuilder().tileColumnsLog2(2).tileRowsLog2(1).build();
        assertThrows(IllegalArgumentException.class, () -> new Av1LargeScaleTileEncoder(WIDTH + 8, HEIGHT, options));
        assertThrows(IllegalArgumentException.class,
                () -> new Av1LargeScaleTileEncoder(WIDTH, HEIGHT, Av1EncoderOptions.forRealtime()));
        var view = view(0, ChromaFormat.YUV420, 8);
        try (var encoder = new Av1LargeScaleTileEncoder(WIDTH, HEIGHT, options)) {
            var tile = new Av1LargeScaleTileEncoder.Tile(view, 0, 0, 0);
            assertThrows(IllegalStateException.class, () -> encoder.encodeTileList(1, 1, List.of(tile)));
            encoder.encodeAnchor(view);
            assertEquals(1, encoder.anchorCount());
            assertThrows(IllegalArgumentException.class, () -> encoder.encodeTileList(1, 1,
                    List.of(new Av1LargeScaleTileEncoder.Tile(view, 1, 0, 0))));
            assertThrows(IllegalArgumentException.class, () -> encoder.encodeTileList(1, 1,
                    List.of(new Av1LargeScaleTileEncoder.Tile(view, 0, 2, 0))));
            assertThrows(IllegalArgumentException.class, () -> encoder.encodeTileList(1, 1, List.of(tile, tile)));
            assertThrows(IllegalArgumentException.class, () -> encoder.encodeTileList(0, 1, List.of(tile)));
            assertThrows(IllegalArgumentException.class, () -> encoder.encodeTileList(1, 1, List.of()));
            assertThrows(IllegalArgumentException.class, () -> encoder.encodeAnchor(YuvPicture.allocate(64, 64,
                    ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED)));
            assertTrue(encoder.codecConfig().length > 4);
        }
    }
}

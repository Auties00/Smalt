package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoLayer;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1EncTesting;
import com.github.auties00.smalt.video.av1.internal.encoder.MetadataObus;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers what the AV1 decoder exports beside the pictures: the ITU-T T.35 and timecode metadata OBUs
 * (AV1 specification 5.8.2 and 5.8.7) of each temporal unit, with the ATSC A/53 captions among the
 * T.35 messages as frame side data; film grain skipped on request and exported either way (7.18.3);
 * and the layer and render size of each frame (6.2.3, 6.8.6).
 *
 * <p>The metadata OBUs are written from the specification's syntax into streams of the module's
 * encoder, and ffmpeg's {@code trace_headers} bitstream filter, an independent parser of the same
 * syntax, must read the values the decoder reports. The grainless frames must be dav1d's output
 * with film grain exported instead of applied, and the exported parameters the ones ffprobe reports
 * through dav1d. The layers of the libaom scalability vector must be the OBU extension identifiers
 * {@code trace_headers} prints for its shown frames, and the render size of a resized libaom stream
 * the size its frame headers code while the frames have the coded sizes dav1d outputs.
 */
@DisplayName("AV1 decoder metadata, film grain export and layers")
class Av1DecoderMetadataTest {
    private static final Rational TIME_BASE = new Rational(1, 90_000);

    private static final int WIDTH = 64;

    private static final int HEIGHT = 48;

    /** A syntax element trace_headers prints: bit position, name, bits and value. */
    private static final Pattern FIELD = Pattern.compile("\\]\\s+\\d+\\s+(\\S+)\\s+[01]+ = (-?\\d+)");

    /** A T.35 message with an extended country code. */
    private static final Av1ItutT35 EXTENDED = new Av1ItutT35(0xFF, 0x12, new byte[]{(byte) 0xAA, (byte) 0xBB,
            (byte) 0xCC});

    /** A T.35 message in the form of HDR10+ (provider code 0x003C, provider oriented code 0x0001). */
    private static final Av1ItutT35 HDR10_PLUS = new Av1ItutT35(0xB5, 0, new byte[]{0x00, 0x3C, 0x00, 0x01, 0x04,
            0x01, 0x40, 0x00, 0x0C, (byte) 0x80, 0x00});

    /** A full timestamp, drop-frame counting with an offset. */
    private static final Av1Timecode FULL = new Av1Timecode(4, true, false, true, 17, OptionalInt.of(42),
            OptionalInt.of(13), OptionalInt.of(9), 7, 99);

    /** A timecode that codes the seconds only. */
    private static final Av1Timecode SECONDS = new Av1Timecode(0, false, true, false, 3, OptionalInt.of(5),
            OptionalInt.empty(), OptionalInt.empty(), 0, 0);

    /** A timecode that codes the seconds and minutes, with a 31-bit offset. */
    private static final Av1Timecode MINUTES = new Av1Timecode(1, false, false, false, 511, OptionalInt.of(59),
            OptionalInt.of(0), OptionalInt.empty(), 31, 0x7FFF_FFFFL);

    /** A timecode that codes no clock fields. */
    private static final Av1Timecode FRAMES_ONLY = new Av1Timecode(2, false, false, true, 0, OptionalInt.empty(),
            OptionalInt.empty(), OptionalInt.empty(), 5, 21);

    @Test
    @DisplayName("T.35 and timecode OBUs reach the frames of their temporal unit as trace_headers reads them")
    void metadataObus() throws Exception {
        var captions = constructs(40);
        var packets = encode(6);
        var obus = new ArrayList<List<byte[]>>();
        obus.add(List.of(t35(EXTENDED, null), timecode(FULL, null), t35(HDR10_PLUS, null)));
        var captionObus = new ByteArrayOutputStream();
        MetadataObus.writeCaptions(captionObus, captions);
        obus.add(List.of(timecode(SECONDS, null), captionObus.toByteArray()));
        obus.add(List.of());
        // an OBU of another layer does not apply; one of the frame's layer does, and the last timecode wins
        obus.add(List.of(t35(EXTENDED, new int[]{0, 1}), timecode(MINUTES, new int[]{0, 0}),
                timecode(FRAMES_ONLY, null)));
        obus.add(List.of(timecode(MINUTES, null)));
        obus.add(List.of(t35(HDR10_PLUS, new int[]{0, 0})));
        var units = new ArrayList<byte[]>();
        for (var i = 0; i < packets.size(); i++) {
            var metadata = new ByteArrayOutputStream();
            for (var element : obus.get(i)) {
                metadata.writeBytes(element);
            }
            units.add(MetadataObus.insert(packets.get(i).data(), metadata.toByteArray()));
        }
        var expectedT35 = List.of(List.of(EXTENDED, HDR10_PLUS), captionMessages(captions), List.<Av1ItutT35>of(),
                List.<Av1ItutT35>of(), List.<Av1ItutT35>of(), List.of(HDR10_PLUS));
        var expectedTimecodes = List.of(Optional.of(FULL), Optional.of(SECONDS), Optional.<Av1Timecode>empty(),
                Optional.of(FRAMES_ONLY), Optional.of(MINUTES), Optional.<Av1Timecode>empty());
        for (var options : List.of(Av1DecoderOptions.defaults(), Av1DecoderOptions.builder().threads(1).build(),
                Av1DecoderOptions.builder().maxFrameDelay(4).build())) {
            var infos = new ArrayList<Av1FrameInfo>();
            var sides = new ArrayList<FrameSideData>();
            decode(units, options, (decoder, frame) -> {
                infos.add(decoder.frameInfo().orElseThrow());
                sides.add(frame.sideData());
            });
            assertEquals(units.size(), infos.size(), options.toString());
            for (var i = 0; i < infos.size(); i++) {
                var info = infos.get(i);
                assertEquals(expectedT35.get(i), info.itutT35(), "T.35 messages of frame " + i);
                assertEquals(expectedTimecodes.get(i), info.timecode(), "timecode of frame " + i);
                assertEquals(0, info.temporalId());
                assertEquals(0, info.spatialId());
                assertEquals(WIDTH, info.renderWidth());
                assertEquals(HEIGHT, info.renderHeight());
                assertTrue(info.filmGrain().isEmpty());
                if (i == 1) {
                    assertArrayEquals(captions, sides.get(i).closedCaptions().orElseThrow(), "captions");
                } else {
                    assertEquals(FrameSideData.NONE, sides.get(i), "side data of frame " + i);
                }
            }
        }
        if (Oracle.find(Oracle.Tool.FFMPEG).isEmpty()) {
            return;
        }
        var file = Scratch.directory("av1-decoder-metadata").resolve("metadata.ivf");
        Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, units));
        var traced = traceMetadata(file);
        assertEquals(units.size(), traced.size(), "traced packets");
        for (var i = 0; i < units.size(); i++) {
            var expected = new ArrayList<Object>();
            for (var obu : obus.get(i)) {
                expected.addAll(parsedBack(obu));
            }
            assertEquals(expected, traced.get(i), "trace_headers reading of the metadata of packet " + i);
        }
    }

    @Test
    @DisplayName("malformed T.35 and timecode OBUs are ignored and the frames still decode")
    void malformedMetadata() throws Exception {
        var packets = encode(3);
        var t35 = t35(EXTENDED, null);
        // the trailing one bit inside the last payload byte: the payload is not whole bytes
        var unaligned = t35.clone();
        unaligned[unaligned.length - 1] = (byte) 0xC0;
        // a country code alone, with an extension byte announced but missing
        var noExtension = obu(new byte[]{4, (byte) 0xFF, (byte) 0x80}, null);
        // a timecode cut before its time offset
        var truncated = obu(new byte[]{5, 0x20, 0x00}, null);
        var units = List.of(MetadataObus.insert(packets.get(0).data(), concat(unaligned, noExtension, truncated)),
                MetadataObus.insert(packets.get(1).data(), concat(truncated, t35)),
                packets.get(2).data());
        var infos = new ArrayList<Av1FrameInfo>();
        decode(units, Av1DecoderOptions.defaults(), (decoder, _) -> infos.add(decoder.frameInfo().orElseThrow()));
        assertEquals(3, infos.size());
        assertEquals(List.of(), infos.get(0).itutT35());
        assertEquals(Optional.empty(), infos.get(0).timecode());
        assertEquals(List.of(EXTENDED), infos.get(1).itutT35());
        assertEquals(Optional.empty(), infos.get(1).timecode());
        assertEquals(List.of(), infos.get(2).itutT35());
    }

    @Test
    @DisplayName("the closed captions of the encoder's frames come back as the frames' side data")
    void captionsRoundTrip() throws Exception {
        var frames = 5;
        var captions = Map.of(0, constructs(3), 2, constructs(62), 3, constructs(31));
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var packets = new ArrayList<Packet>();
        var options = Av1EncoderOptions.forRealtime().toBuilder().dropFrames(false).bitrate(300_000)
                .timeBase(TIME_BASE).build();
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < frames; i++) {
                var side = captions.containsKey(i)
                        ? FrameSideData.builder().closedCaptions(captions.get(i)).build() : FrameSideData.NONE;
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false, side), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        var decoded = new ArrayList<FrameSideData>();
        decode(packets.stream().map(Packet::data).toList(), Av1DecoderOptions.defaults(),
                (_, frame) -> decoded.add(frame.sideData()));
        assertEquals(frames, decoded.size());
        for (var i = 0; i < frames; i++) {
            var expected = captions.get(i);
            var actual = decoded.get(i).closedCaptions();
            if (expected == null) {
                assertTrue(actual.isEmpty(), "no captions on frame " + i);
            } else {
                assertArrayEquals(expected, actual.orElseThrow(), "captions of frame " + i);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"av1-av1-1-b8-23-film_grain-50.ivf, 8", "av1-av1-1-b10-23-film_grain-50.ivf, 10",
            "av1-fate-film_grain.ivf, 10"})
    @DisplayName("without film grain synthesis the frames are dav1d's with grain exported, and the parameters ffprobe's")
    void filmGrainSkippedAndExported(String vector, int depth) throws Exception {
        var file = Conformance.vector(vector);
        var tenBit = depth == 10;
        var skip = Av1DecoderOptions.builder().applyFilmGrain(false).highBitDepth(tenBit).build();
        var grains = new ArrayList<Av1FilmGrain>();
        var skipped = decodeFile(file, skip, (decoder, _) -> grains.add(decoder.frameInfo().orElseThrow()
                .filmGrain().orElseThrow()));
        var applied = decodeFile(file, skip.toBuilder().applyFilmGrain(true).build(), (_, _) -> {
        });
        assertFalse(Arrays.equals(skipped, applied), "the grain changes the frames");
        var applyGrainDefault = new ArrayList<Av1FilmGrain>();
        decodeFile(file, skip.toBuilder().applyFilmGrain(true).build(),
                (decoder, _) -> applyGrainDefault.add(decoder.frameInfo().orElseThrow().filmGrain().orElseThrow()));
        assertEquals(grains, applyGrainDefault, "the parameters do not depend on the synthesis");
        Oracle.assume(Oracle.Tool.FFMPEG);
        var reference = Oracle.decodeVideo(file, List.of("-c:v", "libdav1d", "-export_side_data", "film_grain"),
                tenBit ? "yuv420p10le" : "yuv420p", 0);
        assertArrayEquals(reference, skipped, "dav1d's frames without grain");
        var withGrain = Oracle.decodeVideo(file, List.of("-c:v", "libdav1d"), tenBit ? "yuv420p10le" : "yuv420p", 0);
        assertArrayEquals(withGrain, applied, "dav1d's frames with grain");
        Oracle.assume(Oracle.Tool.FFPROBE);
        var probed = probeFilmGrain(file);
        assertEquals(grains.size(), probed.size(), "frames with film grain");
        for (var i = 0; i < grains.size(); i++) {
            assertEquals(probed.get(i), flatten(grains.get(i)), "film grain of frame " + i);
        }
    }

    @Test
    @DisplayName("an encoded grain of every shape comes back from the frame information")
    void filmGrainOfEncodedStream() throws Exception {
        var fromLuma = Av1FilmGrain.builder().randomSeed(77)
                .lumaPoints(List.of(new Av1FilmGrain.ScalingPoint(16, 40), new Av1FilmGrain.ScalingPoint(235, 10)))
                .chromaScalingFromLuma(true).scalingShift(9)
                .arCoefficients(0, 6, new int[0], new int[]{-30}, new int[]{45}).grainScaleShift(1).overlap(false)
                .clipToRestrictedRange(true).build();
        var chroma = Av1FilmGrain.builder().randomSeed(500)
                .lumaPoints(List.of(new Av1FilmGrain.ScalingPoint(128, 50)))
                .chromaPoints(List.of(new Av1FilmGrain.ScalingPoint(0, 30), new Av1FilmGrain.ScalingPoint(255, 20)),
                        List.of(new Av1FilmGrain.ScalingPoint(10, 25)))
                .scalingShift(8).arCoefficients(1, 8, new int[]{9, -9, 127, -128}, new int[]{1, -2, 3, -4, 11},
                        new int[]{-5, 6, -7, 8, -12})
                .cbCombination(100, 150, 300).crCombination(200, 50, 10).build();
        for (var grain : List.of(fromLuma, chroma, Av1EncoderFilmGrainTest.grain())) {
            var options = Av1EncoderOptions.forRealtime().toBuilder().dropFrames(false).bitrate(300_000)
                    .timeBase(TIME_BASE).filmGrain(Av1FilmGrainTable.constant(grain)).build();
            var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, 3);
            var packets = new ArrayList<Packet>();
            try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
                for (var i = 0; i < pictures.size(); i++) {
                    Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false), packets::add);
                }
                Codecs.finish(encoder, packets::add);
            }
            var exported = new ArrayList<Av1FilmGrain>();
            decode(packets.stream().map(Packet::data).toList(), Av1DecoderOptions.defaults(),
                    (decoder, _) -> exported.add(decoder.frameInfo().orElseThrow().filmGrain().orElseThrow()));
            assertEquals(3, exported.size());
            assertEquals(grain, exported.getFirst(), "the grain of the first frame");
            for (var e : exported) {
                assertEquals(grain, e.toBuilder().randomSeed(grain.randomSeed()).build(), "the grain apart from the seed");
            }
        }
    }

    @Test
    @DisplayName("every layer of a scalable stream names its layer as trace_headers reads the OBU extensions")
    void layers() throws Exception {
        var file = Conformance.vector("av1-av1-1-b8-22-svc-L2T2-2.ivf");
        var ids = new ArrayList<int[]>();
        var layers = new ArrayList<Optional<VideoLayer>>();
        var sizes = new ArrayList<int[]>();
        decodeFile(file, Av1DecoderOptions.builder().allLayers(true).build(), (decoder, frame) -> {
            var info = decoder.frameInfo().orElseThrow();
            ids.add(new int[]{info.temporalId(), info.spatialId()});
            layers.add(frame.sideData().layer());
            sizes.add(new int[]{frame.picture().width(), frame.picture().height(), info.renderWidth(),
                    info.renderHeight()});
        });
        var spatial = new HashSet<Integer>();
        for (var i = 0; i < ids.size(); i++) {
            var id = ids.get(i);
            spatial.add(id[1]);
            assertEquals(Optional.of(new VideoLayer(id[1], 0, VideoLayer.Type.PRIMARY)), layers.get(i), "layer " + i);
            assertEquals(sizes.get(i)[0], sizes.get(i)[2], "render width of frame " + i);
            assertEquals(sizes.get(i)[1], sizes.get(i)[3], "render height of frame " + i);
        }
        assertEquals(2, spatial.size(), "both spatial layers are output");
        var highest = new ArrayList<Optional<VideoLayer>>();
        decodeFile(file, Av1DecoderOptions.defaults(), (_, frame) -> highest.add(frame.sideData().layer()));
        assertTrue(highest.stream().allMatch(Optional::isEmpty), "no layer when only the highest is output");
        Oracle.assume(Oracle.Tool.FFMPEG);
        var shown = traceShownLayers(file);
        assertEquals(shown.size(), ids.size(), "shown frames");
        for (var i = 0; i < ids.size(); i++) {
            assertArrayEquals(shown.get(i), ids.get(i), "temporal and spatial id of frame " + i);
        }
    }

    @Test
    @DisplayName("the render size of resized frames is the size their headers code, apart from the frame size")
    void renderSize() throws Exception {
        var file = Conformance.vector("smalt-av1-render-size.ivf");
        var sizes = new ArrayList<int[]>();
        decodeFile(file, Av1DecoderOptions.defaults(), (decoder, frame) -> {
            var info = decoder.frameInfo().orElseThrow();
            sizes.add(new int[]{frame.picture().width(), frame.picture().height(), info.renderWidth(),
                    info.renderHeight()});
        });
        assertEquals(8, sizes.size());
        for (var size : sizes) {
            assertEquals(352, size[2], "render width");
            assertEquals(288, size[3], "render height");
            assertNotEquals(352, size[0], "the frames are coded smaller");
        }
        Oracle.assume(Oracle.Tool.FFMPEG);
        var trace = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-nostats", "-v", "info",
                "-i", file.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
        var render = new ArrayList<String>();
        for (var line : trace.split("\\R")) {
            var matcher = FIELD.matcher(line);
            if (line.contains("[trace_headers") && matcher.find() && matcher.group(1).startsWith("render_")) {
                render.add(matcher.group(1) + "=" + matcher.group(2));
            }
        }
        assertTrue(render.contains("render_width_minus_1=351") && render.contains("render_height_minus_1=287"),
                render.toString());
        assertTrue(render.stream().allMatch(field -> field.equals("render_width_minus_1=351")
                || field.equals("render_height_minus_1=287") || field.startsWith("render_and_frame_size_different")),
                "the stream codes no other render size: " + render);
        var info = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-nostats", "-c:v", "libdav1d",
                "-i", file.toString(), "-vf", "showinfo", "-f", "null", "-"));
        var matcher = Pattern.compile(" s:(\\d+)x(\\d+) ").matcher(info);
        var i = 0;
        while (matcher.find()) {
            assertEquals(Integer.parseInt(matcher.group(1)), sizes.get(i)[0], "width of frame " + i);
            assertEquals(Integer.parseInt(matcher.group(2)), sizes.get(i)[1], "height of frame " + i);
            i++;
        }
        assertEquals(8, i, "frames dav1d decodes");
    }

    /** Encodes frames of the test video in real time, one packet per frame. */
    private static List<Packet> encode(int frames) throws Exception {
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var packets = new ArrayList<Packet>();
        var options = Av1EncoderOptions.forRealtime().toBuilder().dropFrames(false).bitrate(300_000)
                .timeBase(TIME_BASE).build();
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < frames; i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        assertEquals(frames, packets.size());
        return packets;
    }

    /** Decodes temporal units of the test size, handing each frame and the decoder to {@code sink}. */
    private static void decode(List<byte[]> units, Av1DecoderOptions options, BiConsumer<Av1Decoder, VideoFrame> sink)
            throws Exception {
        var track = VideoTrack.builder().id(1).codec(Codec.AV1).timeBase(TIME_BASE).width(WIDTH).height(HEIGHT).build();
        try (var decoder = new Av1Decoder(track, options)) {
            for (var i = 0; i < units.size(); i++) {
                Codecs.decode(decoder, new Packet(1, units.get(i), i * 3000L, i * 3000L, 3000, i == 0),
                        frame -> sink.accept(decoder, frame));
            }
            Codecs.finish(decoder, frame -> sink.accept(decoder, frame));
        }
    }

    /** Decodes a vector, handing each frame and the decoder to {@code sink}; returns the frames as ffmpeg writes them. */
    private static byte[] decodeFile(Path file, Av1DecoderOptions options, BiConsumer<Av1Decoder, VideoFrame> sink)
            throws Exception {
        var raw = new ByteArrayOutputStream();
        try (var source = MediaSource.of(Files.readAllBytes(file)); var demuxer = Containers.openDemuxer(source)) {
            var track = (VideoTrack) demuxer.tracks().getFirst();
            try (var decoder = new Av1Decoder(track, options)) {
                BiConsumer<Av1Decoder, VideoFrame> both = (d, frame) -> {
                    raw.writeBytes(samples(frame.picture()));
                    sink.accept(d, frame);
                };
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    Codecs.decode(decoder, packet, frame -> both.accept(decoder, frame));
                }
                Codecs.finish(decoder, frame -> both.accept(decoder, frame));
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return raw.toByteArray();
    }

    /** Returns the visible samples of a picture: bytes at 8 bits, 16-bit little-endian words above. */
    private static byte[] samples(Picture picture) {
        var out = new ByteArrayOutputStream();
        switch (picture) {
            case YuvPicture p -> {
                for (var y = 0; y < p.height(); y++) {
                    out.write(p.y(), y * p.yStride(), p.width());
                }
                for (var plane : new byte[][]{p.u(), p.v()}) {
                    for (var y = 0; y < p.chromaHeight(); y++) {
                        out.write(plane, y * p.uvStride(), p.chromaWidth());
                    }
                }
            }
            case Yuv16Picture p -> {
                var planes = new short[][]{p.y(), p.u(), p.v()};
                for (var pl = 0; pl < 3; pl++) {
                    var w = pl == 0 ? p.width() : p.chromaWidth();
                    var h = pl == 0 ? p.height() : p.chromaHeight();
                    var stride = pl == 0 ? p.yStride() : p.uvStride();
                    for (var y = 0; y < h; y++) {
                        for (var x = 0; x < w; x++) {
                            var v = planes[pl][y * stride + x];
                            out.write(v & 0xFF);
                            out.write((v >> 8) & 0xFF);
                        }
                    }
                }
            }
            default -> throw new AssertionError(picture);
        }
        return out.toByteArray();
    }

    /** Returns caption constructs: valid CEA-608 field 1 byte pairs. */
    private static byte[] constructs(int count) {
        var out = new byte[count * 3];
        for (var i = 0; i < count; i++) {
            out[3 * i] = (byte) 0xFC;
            out[3 * i + 1] = (byte) (0x20 + i % 0x5F);
            out[3 * i + 2] = (byte) (0x20 + (3 * i) % 0x5F);
        }
        return out;
    }

    /** Returns the T.35 messages {@link MetadataObus#writeCaptions} writes for caption constructs. */
    private static List<Av1ItutT35> captionMessages(byte[] ccData) {
        var messages = new ArrayList<Av1ItutT35>();
        var count = ccData.length / 3;
        for (var first = 0; first < count; first += 31) {
            var chunk = Math.min(31, count - first);
            var payload = new ByteArrayOutputStream();
            payload.writeBytes(new byte[]{0x00, 0x31, 'G', 'A', '9', '4', 0x03, (byte) (0xC0 | chunk), (byte) 0xFF});
            payload.write(ccData, first * 3, chunk * 3);
            payload.write(0xFF);
            messages.add(new Av1ItutT35(0xB5, 0, payload.toByteArray()));
        }
        return messages;
    }

    /**
     * Writes a T.35 metadata OBU ({@code metadata_obu()} of type 4, {@code metadata_itut_t35()}).
     *
     * @param message the message
     * @param layer the temporal and spatial id of an extension header, or {@code null} for none
     */
    private static byte[] t35(Av1ItutT35 message, int[] layer) {
        var payload = new ByteArrayOutputStream();
        payload.write(4);
        payload.write(message.countryCode());
        if (message.countryCode() == 0xFF) {
            payload.write(message.countryCodeExtension());
        }
        payload.writeBytes(message.payload());
        payload.write(0x80);
        return obu(payload.toByteArray(), layer);
    }

    /**
     * Writes a timecode metadata OBU ({@code metadata_obu()} of type 5, {@code metadata_timecode()}).
     *
     * @param timecode the timecode
     * @param layer the temporal and spatial id of an extension header, or {@code null} for none
     */
    private static byte[] timecode(Av1Timecode timecode, int[] layer) {
        var bits = new StringBuilder();
        put(bits, timecode.countingType(), 5);
        put(bits, timecode.fullTimestamp() ? 1 : 0, 1);
        put(bits, timecode.discontinuity() ? 1 : 0, 1);
        put(bits, timecode.countDropped() ? 1 : 0, 1);
        put(bits, timecode.frames(), 9);
        if (timecode.fullTimestamp()) {
            put(bits, timecode.seconds().orElseThrow(), 6);
            put(bits, timecode.minutes().orElseThrow(), 6);
            put(bits, timecode.hours().orElseThrow(), 5);
        } else {
            put(bits, timecode.seconds().isPresent() ? 1 : 0, 1);
            if (timecode.seconds().isPresent()) {
                put(bits, timecode.seconds().getAsInt(), 6);
                put(bits, timecode.minutes().isPresent() ? 1 : 0, 1);
                if (timecode.minutes().isPresent()) {
                    put(bits, timecode.minutes().getAsInt(), 6);
                    put(bits, timecode.hours().isPresent() ? 1 : 0, 1);
                    if (timecode.hours().isPresent()) {
                        put(bits, timecode.hours().getAsInt(), 5);
                    }
                }
            }
        }
        put(bits, timecode.timeOffsetLength(), 5);
        if (timecode.timeOffsetLength() > 0) {
            put(bits, timecode.timeOffset(), timecode.timeOffsetLength());
        }
        bits.append('1');
        while (bits.length() % 8 != 0) {
            bits.append('0');
        }
        var payload = new byte[1 + bits.length() / 8];
        payload[0] = 5;
        for (var i = 1; i < payload.length; i++) {
            payload[i] = (byte) Integer.parseInt(bits.substring((i - 1) * 8, i * 8), 2);
        }
        return obu(payload, layer);
    }

    /** Appends a value as {@code bits} binary digits. */
    private static void put(StringBuilder out, long value, int bits) {
        for (var i = bits - 1; i >= 0; i--) {
            out.append((value >>> i & 1) != 0 ? '1' : '0');
        }
    }

    /** Wraps a metadata payload in an OBU with a size field and, for a layer, an extension header. */
    private static byte[] obu(byte[] payload, int[] layer) {
        var out = new ByteArrayOutputStream();
        out.write(Obu.OBU_METADATA << 3 | (layer != null ? 0x04 : 0) | 0x02);
        if (layer != null) {
            out.write(layer[0] << 5 | layer[1] << 3);
        }
        var size = payload.length;
        do {
            var b = size & 0x7F;
            size >>>= 7;
            out.write(size != 0 ? b | 0x80 : b);
        } while (size != 0);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /**
     * Returns the syntax elements {@code trace_headers} must print for metadata OBUs this test wrote,
     * in the form {@link #traceMetadata} collects them.
     */
    private static List<Object> parsedBack(byte[] obus) {
        var out = new ArrayList<Object>();
        var position = 0;
        while (position < obus.length) {
            var extension = (obus[position] & 0x04) != 0;
            var at = position + 1 + (extension ? 1 : 0);
            var size = 0;
            for (var shift = 0; ; shift += 7) {
                var b = obus[at++] & 0xFF;
                size |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            var payload = Arrays.copyOfRange(obus, at, at + size);
            out.add(describe(payload));
            position = at + size;
        }
        return out;
    }

    /** Returns the fields of one metadata payload this test wrote, as {@code name=value} text. */
    private static String describe(byte[] payload) {
        var fields = new LinkedHashMap<String, Long>();
        if (payload[0] == 4) {
            var country = payload[1] & 0xFF;
            fields.put("itu_t_t35_country_code", (long) country);
            var start = 2;
            if (country == 0xFF) {
                fields.put("itu_t_t35_country_code_extension_byte", (long) (payload[2] & 0xFF));
                start = 3;
            }
            for (var i = start; i < payload.length - 1; i++) {
                fields.put("itu_t_t35_payload_bytes[" + (i - start) + "]", (long) (payload[i] & 0xFF));
            }
        } else {
            var bits = new StringBuilder();
            for (var i = 1; i < payload.length; i++) {
                put(bits, payload[i] & 0xFF, 8);
            }
            var reader = new int[]{0};
            fields.put("counting_type", read(bits, reader, 5));
            var full = read(bits, reader, 1);
            fields.put("full_timestamp_flag", full);
            fields.put("discontinuity_flag", read(bits, reader, 1));
            fields.put("cnt_dropped_flag", read(bits, reader, 1));
            fields.put("n_frames", read(bits, reader, 9));
            if (full == 1) {
                fields.put("seconds_value", read(bits, reader, 6));
                fields.put("minutes_value", read(bits, reader, 6));
                fields.put("hours_value", read(bits, reader, 5));
            } else {
                var secondsFlag = read(bits, reader, 1);
                fields.put("seconds_flag", secondsFlag);
                if (secondsFlag == 1) {
                    fields.put("seconds_value", read(bits, reader, 6));
                    var minutesFlag = read(bits, reader, 1);
                    fields.put("minutes_flag", minutesFlag);
                    if (minutesFlag == 1) {
                        fields.put("minutes_value", read(bits, reader, 6));
                        var hoursFlag = read(bits, reader, 1);
                        fields.put("hours_flag", hoursFlag);
                        if (hoursFlag == 1) {
                            fields.put("hours_value", read(bits, reader, 5));
                        }
                    }
                }
            }
            var length = read(bits, reader, 5);
            fields.put("time_offset_length", length);
            if (length > 0) {
                fields.put("time_offset_value", read(bits, reader, (int) length));
            }
        }
        return fields.toString();
    }

    private static long read(StringBuilder bits, int[] position, int count) {
        var value = Long.parseLong(bits.substring(position[0], position[0] + count), 2);
        position[0] += count;
        return value;
    }

    /**
     * Returns, per packet, the T.35 and timecode metadata OBUs ffmpeg's {@code trace_headers} prints,
     * each as the text of its fields.
     */
    private static List<List<Object>> traceMetadata(Path file) {
        var output = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-nostats", "-v", "info",
                "-i", file.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
        var packets = new ArrayList<List<Object>>();
        LinkedHashMap<String, Long> fields = null;
        for (var line : output.split("\\R")) {
            if (!line.contains("[trace_headers")) {
                continue;
            }
            if (line.contains("] Packet: ")) {
                packets.add(new ArrayList<>());
                continue;
            }
            var matcher = FIELD.matcher(line);
            if (!matcher.find()) {
                continue;
            }
            var name = matcher.group(1);
            var value = Long.parseLong(matcher.group(2));
            if (name.equals("metadata_type")) {
                fields = value == 4 || value == 5 ? new LinkedHashMap<>() : null;
                if (fields != null) {
                    packets.getLast().add(fields);
                }
            } else if (name.startsWith("obu_") || name.startsWith("trailing_")) {
                if (name.equals("obu_type")) {
                    fields = null;
                }
            } else if (fields != null) {
                fields.put(name, value);
            }
        }
        var out = new ArrayList<List<Object>>();
        for (var packet : packets) {
            out.add(packet.stream().map(Object::toString).map(Object.class::cast).toList());
        }
        return out;
    }

    /**
     * Returns the {@code temporal_id} and {@code spatial_id} of the frame headers {@code trace_headers}
     * prints that show a frame, in stream order; a header without an extension has both 0.
     */
    private static List<int[]> traceShownLayers(Path file) {
        var output = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-nostats", "-v", "info",
                "-i", file.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
        var shown = new ArrayList<int[]>();
        var temporal = 0;
        var spatial = 0;
        var header = false;
        for (var line : output.split("\\R")) {
            var matcher = FIELD.matcher(line);
            if (!line.contains("[trace_headers") || !matcher.find()) {
                continue;
            }
            var name = matcher.group(1);
            var value = Integer.parseInt(matcher.group(2));
            switch (name) {
                case "obu_type" -> {
                    header = value == Obu.OBU_FRAME_HDR || value == Obu.OBU_FRAME;
                    temporal = 0;
                    spatial = 0;
                }
                case "temporal_id" -> temporal = value;
                case "spatial_id" -> spatial = value;
                case "show_existing_frame", "show_frame" -> {
                    if (header && value == 1) {
                        shown.add(new int[]{temporal, spatial});
                    }
                }
                default -> {
                }
            }
        }
        return shown;
    }

    /** Returns the film grain parameters of each frame ffprobe reports through dav1d, as {@link #flatten} text. */
    private static List<String> probeFilmGrain(Path file) {
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-export_side_data", "film_grain", "-show_frames", "-of", "flat", file.toString())),
                java.nio.charset.StandardCharsets.UTF_8);
        var frames = new LinkedHashMap<Integer, Map<String, String>>();
        var entry = Pattern.compile("^frames\\.frame\\.(\\d+)\\.side_data_list\\.side_data\\.\\d+\\.(.+?)=\"?(.*?)\"?$");
        for (var line : output.split("\\R")) {
            var matcher = entry.matcher(line);
            if (matcher.find()) {
                frames.computeIfAbsent(Integer.parseInt(matcher.group(1)), _ -> new LinkedHashMap<>())
                        .put(matcher.group(2).replaceFirst("^components\\.component\\.", "c"), matcher.group(3));
            }
        }
        var out = new ArrayList<String>();
        for (var fields : frames.values()) {
            if (!"av1".equals(fields.get("type"))) {
                continue;
            }
            var text = new StringBuilder();
            for (var name : List.of("seed", "chroma_scaling_from_luma", "scaling_shift", "ar_coeff_lag",
                    "ar_coeff_shift", "grain_scale_shift", "overlap_flag", "limit_output_range",
                    "c0.y_points_value", "c0.y_points_scaling", "c0.ar_coeffs_y",
                    "c1.uv_points_value", "c1.uv_points_scaling", "c1.ar_coeffs_uv", "c1.uv_mult", "c1.uv_mult_luma",
                    "c1.uv_offset", "c2.uv_points_value", "c2.uv_points_scaling", "c2.ar_coeffs_uv", "c2.uv_mult",
                    "c2.uv_mult_luma", "c2.uv_offset")) {
                text.append(name).append('=').append(fields.getOrDefault(name, "")).append('\n');
            }
            out.add(text.toString());
        }
        return out;
    }

    /**
     * Returns exported film grain parameters as {@link #probeFilmGrain} prints ffprobe's: multipliers
     * and offsets relative to their neutral values, coefficient lists only for the planes that code
     * them.
     */
    private static String flatten(Av1FilmGrain grain) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("seed", Integer.toString(grain.randomSeed()));
        fields.put("chroma_scaling_from_luma", grain.chromaScalingFromLuma() ? "1" : "0");
        fields.put("scaling_shift", Integer.toString(grain.scalingShift()));
        fields.put("ar_coeff_lag", Integer.toString(grain.arCoefficientLag()));
        fields.put("ar_coeff_shift", Integer.toString(grain.arCoefficientShift()));
        fields.put("grain_scale_shift", Integer.toString(grain.grainScaleShift()));
        fields.put("overlap_flag", grain.overlap() ? "1" : "0");
        fields.put("limit_output_range", grain.clipToRestrictedRange() ? "1" : "0");
        fields.put("c0.y_points_value", values(grain.lumaPoints(), true));
        fields.put("c0.y_points_scaling", values(grain.lumaPoints(), false));
        fields.put("c0.ar_coeffs_y", grain.lumaPoints().isEmpty() ? "" : join(grain.lumaArCoefficients()));
        var chroma = List.of(grain.cbPoints(), grain.crPoints());
        var coefficients = List.of(grain.cbArCoefficients(), grain.crArCoefficients());
        var multipliers = new int[][]{{grain.cbMultiplier(), grain.cbLumaMultiplier(), grain.cbOffset()},
                {grain.crMultiplier(), grain.crLumaMultiplier(), grain.crOffset()}};
        for (var pl = 0; pl < 2; pl++) {
            var prefix = "c" + (pl + 1) + ".";
            var points = chroma.get(pl);
            fields.put(prefix + "uv_points_value", values(points, true));
            fields.put(prefix + "uv_points_scaling", values(points, false));
            fields.put(prefix + "ar_coeffs_uv", points.isEmpty() && !grain.chromaScalingFromLuma() ? ""
                    : join(coefficients.get(pl)));
            fields.put(prefix + "uv_mult", Integer.toString(multipliers[pl][0] - 128));
            fields.put(prefix + "uv_mult_luma", Integer.toString(multipliers[pl][1] - 128));
            fields.put(prefix + "uv_offset", Integer.toString(multipliers[pl][2] - 256));
        }
        var text = new StringBuilder();
        fields.forEach((name, value) -> text.append(name).append('=').append(value).append('\n'));
        return text.toString();
    }

    private static String values(List<Av1FilmGrain.ScalingPoint> points, boolean value) {
        var out = new StringBuilder();
        for (var point : points) {
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(value ? point.value() : point.scaling());
        }
        return out.toString();
    }

    private static String join(int[] values) {
        var out = new StringBuilder();
        for (var v : values) {
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(v);
        }
        return out.toString();
    }
}

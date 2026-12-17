package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the stream tools of the HEVC encoder (G250): slices, periodic intra refresh with recovery points, temporal
 * layers and their sub-bitstreams, the hypothetical reference decoder signaling (checked by {@link HevcHrdVerifier},
 * an exact model of ITU-T H.265 Annex C, itself checked on a stream libx265 coded with {@code hrd=1} through ffmpeg
 * as a black box, and by ffmpeg's {@code trace_headers} filter, which parses the same values independently) and
 * two-pass rate control. Every stream is decoded by Smalt's decoder, ffmpeg and the HM reference decoder, which must
 * verify the MD5 hash of every picture and agree sample for sample.
 */
@DisplayName("HEVC encoder stream tools")
class HevcEncoderStreamToolsTest {
    private static HevcEncoderOptions.Builder base() {
        return HevcEncoderOptions.builder().rateControl(HevcRateControl.CONSTANT_QUALITY).quality(30)
                .pictureHash(HevcPictureHash.MD5).packetFormat(HevcPacketFormat.ANNEX_B);
    }

    /** Returns the NAL units of a packet in the byte stream format. */
    private static List<HevcToolsHarness.Unit> units(Packet packet) {
        return HevcToolsHarness.units(packet.data());
    }

    @Nested
    @DisplayName("slices")
    class Slices {
        @Test
        @DisplayName("each picture is divided into slices of whole rows that every decoder reconstructs")
        void rows() throws Exception {
            var pictures = HevcEncoderHarness.sequence(192, 320, 4, 21);
            var options = base().slices(3).bFrames(1).keyframeInterval(4).threads(3).build();
            var encoded = HevcEncoderHarness.encode(192, 320, options, pictures);
            var parsed = HevcToolsHarness.parse(encoded.annexB());
            assertEquals(3 * pictures.size(), parsed.slices().size());
            assertTrue(parsed.pps().loopFilterAcrossSlices, "pps_loop_filter_across_slices_enabled_flag");
            // five rows of three coding tree blocks: slices of rows 0, 1 and 2, 3 and 4
            var addresses = new int[]{0, 3, 9};
            var entryPoints = new int[]{0, 1, 1};
            for (var i = 0; i < parsed.slices().size(); i++) {
                var header = parsed.slices().get(i);
                assertEquals(i % 3 == 0, header.firstSliceSegmentInPic);
                assertEquals(addresses[i % 3], header.sliceAddressRs, "slice " + i);
                assertEquals(entryPoints[i % 3], header.numEntryPoints, "slice " + i);
                assertTrue(header.loopFilterAcrossSlices, "slice " + i);
            }
            HevcToolsHarness.decodeEverywhere("slices-rows", encoded, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("the stream does not depend on the thread count, and a picture holds at most one slice per row")
        void threads() throws Exception {
            var pictures = HevcEncoderHarness.sequence(128, 192, 3, 22);
            var options = base().slices(8).bFrames(0).keyframeInterval(8);
            var one = HevcEncoderHarness.encode(128, 192, options.threads(1).build(), pictures);
            var many = HevcEncoderHarness.encode(128, 192, options.threads(4).build(), pictures);
            assertArrayEquals(one.annexB(), many.annexB());
            assertEquals(3 * pictures.size(), HevcToolsHarness.parse(many.annexB()).slices().size());
            HevcToolsHarness.decodeEverywhere("slices-many", many, "yuv420p", pictures.size());
        }

        @Test
        @DisplayName("a slice decodes without the others")
        void independent() throws Exception {
            var pictures = HevcEncoderHarness.sequence(64, 192, 1, 23);
            var lossless = base().slices(3).lossless(true).bFrames(0).pictureHash(HevcPictureHash.NONE).build();
            var encoded = HevcEncoderHarness.encode(64, 192, lossless, pictures);
            var units = HevcToolsHarness.units(encoded.annexB());
            var kept = new ArrayList<HevcToolsHarness.Unit>();
            var slice = 0;
            for (var unit : units) {
                if (!unit.vcl() || slice++ != 1) {
                    kept.add(unit);
                }
            }
            // ffmpeg decodes the first and the last slice without the middle one: the first and the last row of the
            // lossless source, which has no loop filters
            var file = HevcEncoderHarness.write("slices-gap.hevc", HevcToolsHarness.join(kept));
            var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), null, List.of("-v", "quiet",
                    "-f", "hevc", "-i", file.toString(), "-f", "rawvideo", "-pix_fmt", "yuv420p", "-"));
            assertEquals(0, result.exitCode());
            var decoded = result.stdout();
            var source = (YuvPicture) pictures.getFirst();
            for (var y = 0; y < 192; y++) {
                if (y >= 64 && y < 128) {
                    continue;
                }
                assertArrayEquals(Arrays.copyOfRange(source.y(), y * source.yStride(), y * source.yStride() + 64),
                        Arrays.copyOfRange(decoded, y * 64, y * 64 + 64), "row " + y);
            }
        }

        @Test
        @DisplayName("slice counts outside 1 to 600 and above the level's limit are rejected")
        void limits() throws MediaException.LimitExceeded {
            assertThrows(IllegalArgumentException.class, () -> base().slices(0).build());
            assertThrows(IllegalArgumentException.class, () -> base().slices(601).build());
            // level 2.1 allows 20 slice segments per picture
            var options = base().slices(21).level(HevcLevel.LEVEL_2_1).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(64, 64 * 21, options));
            new HevcEncoder(64, 64 * 21, options.toBuilder().slices(20).build()).close();
        }
    }

    @Nested
    @DisplayName("intra refresh")
    class IntraRefresh {
        private static final int WIDTH = 128;

        private static final int HEIGHT = 320;

        private static HevcEncoderOptions options() {
            return base().intraRefresh(5).bFrames(3).keyframeInterval(3).build();
        }

        @Test
        @DisplayName("only the first picture is an IDR picture; each cycle starts with a recovery point and refreshes "
                + "one row per picture below which a slice starts without loop filtering across it")
        void structure() throws Exception {
            var pictures = HevcEncoderHarness.sequence(WIDTH, HEIGHT, 12, 31);
            var encoded = HevcEncoderHarness.encode(WIDTH, HEIGHT, options(), pictures);
            assertEquals(pictures.size(), encoded.packets().size());
            for (var i = 0; i < encoded.packets().size(); i++) {
                var packet = encoded.packets().get(i);
                assertEquals(i == 0, packet.flags().contains(PacketFlag.KEY), "packet " + i);
                assertEquals(i * 3000L, packet.pts(), "no B pictures reorder the packets");
                var units = units(packet);
                var recovery = recoveryPoint(units);
                // the cycle of five pictures starts after the IDR picture, at pictures 1, 6 and 11
                assertEquals(i > 0 && (i - 1) % 5 == 0 ? 4 : -1, recovery, "recovery_poc_cnt of picture " + i);
                assertEquals(i == 0 || recovery >= 0, units.stream().anyMatch(u -> u.type() == HevcNal.SPS),
                        "the parameter sets of picture " + i);
            }
            var parsed = HevcToolsHarness.parse(encoded.annexB());
            var slices = parsed.slices();
            var index = 0;
            for (var i = 0; i < pictures.size(); i++) {
                var band = i == 0 ? -1 : (i - 1) % 5;
                var expected = i == 0 || band == 4 ? 1 : 2;
                for (var k = 0; k < expected; k++) {
                    var header = slices.get(index++);
                    assertEquals(k == 0 ? 0 : 2 * (band + 1), header.sliceAddressRs, "picture " + i + " slice " + k);
                    assertEquals(k == 0, header.loopFilterAcrossSlices, "picture " + i + " slice " + k);
                }
            }
            assertEquals(slices.size(), index);
            // ffmpeg 8.0 applies the edge offsets of the sample adaptive offset to the last row of the refreshed rows
            // from the row below, whose slice turns the loop filters off across its upper boundary, which 8.7.3.2
            // forbids (the neighbor's slice_loop_filter_across_slices_enabled_flag is 0); HM's TAppDecoder and
            // Smalt's decoder both verify every MD5 hash
            HevcToolsHarness.decodeSmaltAndHm("refresh", encoded, pictures.size());
        }

        @Test
        @DisplayName("a decoder that starts at a recovery point outputs the exact pictures from the end of its cycle on")
        void recovers() throws Exception {
            var pictures = HevcEncoderHarness.sequence(WIDTH, HEIGHT, 16, 32);
            var encoded = HevcEncoderHarness.encode(WIDTH, HEIGHT, options(), pictures);
            var full = HevcEncoderHarness.raw(HevcEncoderHarness.decode(encoded));
            var frame = WIDTH * HEIGHT * 3 / 2;
            // start at the second recovery point, picture 6, whose cycle ends with picture 10: Smalt's decoder
            // generates the missing reference (8.3.3.2), outputs the pictures from the end of the cycle on and
            // verifies their MD5 hashes, which HM verifies on the whole stream
            var cut = new HevcEncoderHarness.Encoded(encoded.packets().subList(6, encoded.packets().size()), null,
                    encoded.options());
            var decoded = HevcEncoderHarness.decode(cut);
            assertEquals(6, decoded.size(), "pictures 10 to 15");
            assertArrayEquals(Arrays.copyOfRange(full, 10 * frame, 16 * frame), HevcEncoderHarness.raw(decoded));
            for (var i = 0; i < decoded.size(); i++) {
                assertEquals((10 + i) * 3000L, decoded.get(i).pts());
            }
        }

        @Test
        @DisplayName("a keyframe request codes an IDR picture and restarts the cycle")
        void request() throws Exception {
            var pictures = HevcEncoderHarness.sequence(WIDTH, HEIGHT, 8, 33);
            var packets = new ArrayList<Packet>();
            try (var encoder = new HevcEncoder(WIDTH, HEIGHT, options())) {
                for (var i = 0; i < pictures.size(); i++) {
                    if (i == 3) {
                        encoder.requestKeyframe();
                    }
                    Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false), packets::add);
                }
                Codecs.finish(encoder, packets::add);
            }
            assertTrue(packets.get(3).flags().contains(PacketFlag.KEY));
            assertEquals(4, recoveryPoint(units(packets.get(4))));
            assertEquals(-1, recoveryPoint(units(packets.get(2))));
        }

        @Test
        @DisplayName("intra refresh cannot be combined with temporal layers or tiles, and its period is checked")
        void limits() {
            assertThrows(IllegalArgumentException.class, () -> base().intraRefresh(1).build());
            assertThrows(IllegalArgumentException.class, () -> base().intraRefresh(4097).build());
            assertThrows(IllegalArgumentException.class, () -> base().intraRefresh(4).temporalLayers(2).build());
            assertThrows(IllegalArgumentException.class, () -> base().intraRefresh(4).tiles(2, 1).build());
            assertTrue(base().intraRefresh(4).noIntraRefresh().build().intraRefresh().isEmpty());
        }

        /** Returns the {@code recovery_poc_cnt} of the recovery point SEI message of an access unit, or -1. */
        private static int recoveryPoint(List<HevcToolsHarness.Unit> units) {
            for (var unit : units) {
                if (unit.type() != HevcNal.PREFIX_SEI) {
                    continue;
                }
                var payload = unit.rbsp();
                var offset = 0;
                while (offset < payload.length - 1) {
                    var type = payload[offset++] & 0xFF;
                    var size = payload[offset++] & 0xFF;
                    if (type == 6) {
                        var bits = new HevcHrdVerifier.Bits(Arrays.copyOfRange(payload, offset, offset + size));
                        var count = (int) bits.se();
                        assertEquals(1, bits.bit(), "exact_match_flag");
                        assertEquals(0, bits.bit(), "broken_link_flag");
                        return count;
                    }
                    offset += size;
                }
            }
            return -1;
        }
    }

    @Nested
    @DisplayName("temporal layers")
    class TemporalLayers {
        /** The layer of each of 12 pictures with an IDR picture at 0 and 8, for three layers. */
        private static final int[] LAYERS = {0, 2, 1, 2, 0, 2, 1, 2, 0, 2, 1, 2};

        private static HevcEncoderOptions options() {
            return base().temporalLayers(3).keyframeInterval(8).bFrames(3).build();
        }

        @Test
        @DisplayName("each picture's NAL units carry its layer and the parameter sets announce nested sub-layers")
        void signaling() throws Exception {
            var pictures = HevcEncoderHarness.sequence(96, 64, 12, 41);
            var encoded = HevcEncoderHarness.encode(96, 64, options(), pictures);
            assertEquals(pictures.size(), encoded.packets().size());
            for (var i = 0; i < pictures.size(); i++) {
                var packet = encoded.packets().get(i);
                for (var unit : units(packet)) {
                    var parameterSet = unit.type() >= HevcNal.VPS && unit.type() <= HevcNal.PPS;
                    assertEquals(parameterSet ? 0 : LAYERS[i], unit.temporalId(), "picture " + i + " NAL "
                            + unit.type());
                }
                assertEquals(LAYERS[i] == 2, packet.flags().contains(PacketFlag.DISCARDABLE), "picture " + i);
            }
            var sps = HevcToolsHarness.parse(encoded.annexB()).sps();
            assertEquals(3, sps.maxSubLayers);
            var config = HevcEncoderHarness.encode(96, 64, options().toBuilder()
                    .packetFormat(HevcPacketFormat.LENGTH_PREFIXED).build(), pictures.subList(0, 2)).config();
            // numTemporalLayers 3, temporalIdNested 1 and lengthSizeMinusOne 3
            assertEquals((3 << 3) | (1 << 2) | 3, config[21] & 0x3F);
            HevcToolsHarness.decodeEverywhere("layers", encoded, "yuv420p", pictures.size());
        }

        @ParameterizedTest(name = "layers 0 to {0}")
        @ValueSource(ints = {0, 1})
        @DisplayName("the NAL units of the lower layers form a stream that every decoder reconstructs exactly")
        void subBitstream(int highest) throws Exception {
            var pictures = HevcEncoderHarness.sequence(96, 64, 12, 42);
            var encoded = HevcEncoderHarness.encode(96, 64, options(), pictures);
            var full = HevcEncoderHarness.decode(encoded);
            var packets = new ArrayList<Packet>();
            var expected = new ByteArrayOutputStream();
            for (var i = 0; i < pictures.size(); i++) {
                if (LAYERS[i] > highest) {
                    continue;
                }
                var packet = encoded.packets().get(i);
                var kept = units(packet).stream().filter(unit -> unit.temporalId() <= highest).toList();
                packets.add(new Packet(packet.trackId(), HevcToolsHarness.join(kept), packet.pts(), packet.dts(),
                        packet.duration(), packet.flags(), packet.sideData()));
                expected.writeBytes(HevcEncoderHarness.raw(full.get(i).picture()));
            }
            var extracted = new HevcEncoderHarness.Encoded(packets, null, encoded.options());
            var decoded = HevcToolsHarness.decodeEverywhere("layers-" + highest, extracted, "yuv420p",
                    packets.size());
            assertArrayEquals(expected.toByteArray(), HevcEncoderHarness.raw(decoded));
        }

        @Test
        @DisplayName("layer counts outside 1 to 4 and combinations with the hypothetical reference decoder are rejected")
        void limits() {
            assertThrows(IllegalArgumentException.class, () -> base().temporalLayers(0).build());
            assertThrows(IllegalArgumentException.class, () -> base().temporalLayers(5).build());
            assertThrows(IllegalArgumentException.class, () -> base().rateControl(HevcRateControl.CONSTANT_BITRATE)
                    .temporalLayers(2).hrd(true).build());
        }
    }

    @Nested
    @DisplayName("the hypothetical reference decoder")
    class Hrd {
        private static final int WIDTH = 128;

        private static final int HEIGHT = 64;

        private static final int FRAMES = 60;

        /**
         * A clip whose complexity changes: still content, which a constant bitrate stream must pad, heavy noise,
         * which fills the buffer, and moderate motion.
         */
        static List<Picture> clip(int height) {
            var pictures = new ArrayList<Picture>();
            var still = HevcEncoderHarness.picture(WIDTH, height, 0, 51, 8);
            for (var i = 0; i < 20; i++) {
                pictures.add(still);
            }
            var random = new Random(52);
            for (var i = 0; i < 20; i++) {
                var picture = (YuvPicture) HevcEncoderHarness.copy(HevcEncoderHarness.picture(WIDTH, height, i, 53, 8));
                for (var k = 0; k < picture.y().length; k++) {
                    picture.y()[k] = (byte) Math.clamp((picture.y()[k] & 0xFF) + random.nextInt(81) - 40, 0, 255);
                }
                pictures.add(picture);
            }
            pictures.addAll(HevcEncoderHarness.sequence(WIDTH, height, 20, 54));
            return pictures;
        }

        static HevcEncoderOptions.Builder cbr(long bitrate) {
            return HevcEncoderOptions.builder().frameRate(new Rational(30, 1)).rateControl(HevcRateControl.CONSTANT_BITRATE)
                    .bitrate(bitrate).packetFormat(HevcPacketFormat.ANNEX_B).speed(HevcEncoderSpeed.FAST)
                    .pictureHash(HevcPictureHash.MD5).keyframeInterval(30).hrd(true);
        }

        record Case(String name, HevcEncoderOptions options) {
            @Override
            public String toString() {
                return name;
            }
        }

        static Stream<Case> cases() {
            return Stream.of(
                    new Case("CBR 300 kbps, B pictures", cbr(300_000).build()),
                    new Case("CBR 150 kbps, one-second buffer", cbr(150_000).bufferSize(Duration.ofSeconds(1))
                            .build()),
                    new Case("CBR 29.97 pictures per second, I and P", cbr(250_000).bFrames(0)
                            .frameRate(new Rational(30_000, 1001)).build()),
                    new Case("CBR length-prefixed packets", cbr(300_000).packetFormat(HevcPacketFormat.LENGTH_PREFIXED)
                            .build()),
                    new Case("CBR real-time preset", HevcEncoderOptions.forRealtime().toBuilder().bitrate(200_000)
                            .pictureHash(HevcPictureHash.MD5).hrd(true).build()),
                    new Case("CBR interlaced fields", cbr(400_000).fieldOrder(FieldOrder.TOP_FIRST).build()),
                    new Case("CBR intra refresh and slices", cbr(300_000).intraRefresh(10).slices(2).build()),
                    new Case("VBR average bitrate", cbr(300_000).rateControl(HevcRateControl.AVERAGE_BITRATE).build()),
                    new Case("VBR tight buffer", cbr(300_000).rateControl(HevcRateControl.AVERAGE_BITRATE)
                            .maxBitrate(400_000).bufferSize(Duration.ofMillis(400)).build()));
        }

        record Encoded(HevcEncoderHarness.Encoded encoded, List<HevcHrdVerifier.Nal> nals, List<Long> display) {
            HevcHrdVerifier.Report verify() {
                return HevcHrdVerifier.verify(nals, display, null);
            }
        }

        static Encoded encode(HevcEncoderOptions options) throws Exception {
            var height = options.fieldOrder().isInterlaced() ? 2 * HEIGHT : HEIGHT;
            var pictures = clip(height);
            var encoded = HevcEncoderHarness.encode(WIDTH, height, options, pictures);
            var nals = new ArrayList<HevcHrdVerifier.Nal>();
            var display = new ArrayList<Long>();
            var fields = options.fieldOrder().isInterlaced();
            for (var packet : encoded.packets()) {
                var units = options.packetFormat() == HevcPacketFormat.ANNEX_B ? HevcHrdVerifier.annexB(packet.data())
                        : HevcHrdVerifier.lengthPrefixed(packet.data());
                // the output index of the packet's picture: its frame, and the field of an interlaced frame
                var index = fields ? Math.round(packet.pts() / 1500.0) : packet.pts() / 3000;
                for (var unit : units) {
                    nals.add(unit);
                    display.add(index);
                }
            }
            return new Encoded(encoded, nals, display);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("cases")
        @DisplayName("the stream conforms to the decoder it signals")
        void conforms(Case test) throws Exception {
            var stream = encode(test.options());
            var report = stream.verify();
            var options = test.options();
            var cbrMode = options.rateControl() == HevcRateControl.CONSTANT_BITRATE;
            var maxBitrate = options.maxBitrate().orElse(cbrMode ? options.bitrate() : 2 * options.bitrate());
            assertEquals(maxBitrate / 64 * 64, report.bitRate());
            assertEquals(cbrMode, report.cbr());
            assertTrue(report.fixedPictureRate(), "fixed_pic_rate_general_flag");
            var fields = options.fieldOrder().isInterlaced();
            assertEquals(FRAMES * (fields ? 2 : 1), report.accessUnits());
            for (var packet : stream.encoded().packets()) {
                var units = options.packetFormat() == HevcPacketFormat.ANNEX_B ? HevcHrdVerifier.annexB(packet.data())
                        : HevcHrdVerifier.lengthPrefixed(packet.data());
                assertEquals(HevcNal.AUD, units.getFirst().type(), "every packet starts with an access unit delimiter");
                if (packet.flags().contains(PacketFlag.KEY)) {
                    assertTrue(units.stream().anyMatch(nal -> nal.type() == HevcNal.SPS),
                            "an IRAP access unit carries the parameter sets");
                }
            }
            if (report.cbr()) {
                // still frames cost almost nothing as frames; as fields each is predicted from the other parity
                assertTrue(fields || report.fillerUnits() > 0, "a constant bitrate stream over still content carries "
                        + "filler");
                var arrived = report.lastRemoval().toDouble() * report.bitRate();
                assertTrue(arrived - report.totalBits() <= report.cpbSize() && arrived >= report.totalBits(),
                        "arrived " + arrived + ", stream " + report.totalBits());
            } else {
                assertEquals(0, report.fillerUnits());
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("cases")
        @DisplayName("ffmpeg parses the same HRD parameters and timing, and every decoder reconstructs the pictures")
        void decoders(Case test) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var stream = encode(test.options());
            var report = stream.verify();
            var file = HevcEncoderHarness.write("hrd-" + test.name().replaceAll("\\W+", "-") + ".hevc",
                    stream.encoded().annexB());
            var trace = trace(file);
            assertEquals(List.of(1L), distinct(trace, "nal_hrd_parameters_present_flag"));
            assertEquals(List.of(report.bitRate() / 64 - 1), distinct(trace, "bit_rate_value_minus1[0]"));
            assertEquals(List.of(report.cpbSize() / 16 - 1), distinct(trace, "cpb_size_value_minus1[0]"));
            assertEquals(List.of(report.cbr() ? 1L : 0L), distinct(trace, "cbr_flag[0]"));
            assertEquals(report.removalDelays().stream().map(delay -> delay - 1).toList(),
                    values(trace, "au_cpb_removal_delay_minus1"));
            assertEquals(report.outputDelays(), values(trace, "pic_dpb_output_delay"));
            assertEquals(report.initialDelays(), values(trace, "nal_initial_cpb_removal_delay[0]"));
            assertEquals(report.fillerUnits(), values(trace, "nal_unit_type").stream()
                    .filter(type -> type == HevcNal.FD).count());
            var name = "hrd-" + test.name().replaceAll("\\W+", "-");
            if (test.options().intraRefresh().isPresent()) {
                // ffmpeg filters across the slice boundaries of intra refresh wrongly (see IntraRefresh.structure)
                HevcToolsHarness.decodeSmaltAndHm(name, stream.encoded(), FRAMES);
                return;
            }
            if (!test.options().fieldOrder().isInterlaced()) {
                HevcToolsHarness.decodeEverywhere(name, stream.encoded(), "yuv420p", FRAMES);
                return;
            }
            // decoders weave the fields into frames (Smalt, HM) or output them as pictures of their own (ffmpeg)
            assertEquals(FRAMES, HevcEncoderHarness.decode(stream.encoded()).size());
            var annexB = stream.encoded().annexB();
            assertEquals(2L * FRAMES * WIDTH * HEIGHT * 3 / 2,
                    HevcEncoderHarness.ffmpeg(name, annexB, "yuv420p").length);
            HevcToolsHarness.hm(name, annexB, 2 * FRAMES);
        }

        @Test
        @DisplayName("the decoder's parameters are fixed, so the bitrate cannot change")
        void fixedBitrate() throws MediaException.LimitExceeded {
            try (var encoder = new HevcEncoder(WIDTH, HEIGHT, cbr(300_000).build())) {
                assertThrows(IllegalStateException.class, () -> encoder.setTargetBitrate(200_000));
            }
            assertThrows(IllegalArgumentException.class, () -> cbr(300_000).maxBitrate(400_000).build());
            assertThrows(IllegalArgumentException.class, () -> cbr(300_000)
                    .rateControl(HevcRateControl.CONSTANT_QUALITY).build());
            assertThrows(IllegalArgumentException.class, () -> cbr(300_000).lossless(true).build());
            var tiny = cbr(300_000).bufferSize(Duration.ofMillis(40)).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(WIDTH, HEIGHT, tiny));
            assertTrue(cbr(300_000).build().toString().contains("hrd=true"));
        }

        @Nested
        @DisplayName("the reference model")
        class Model {
            /** A stream libx265 coded with a hypothetical reference decoder through ffmpeg, a black-box reference. */
            private byte[] x265() throws IOException {
                Oracle.assumeEncoder("libx265");
                var file = Fixtures.ffmpeg("hevc", List.of("-f", "lavfi", "-i", "testsrc2=size=160x96:rate=25,"
                                + "noise=alls=20:allf=t+u"),
                        List.of("-frames:v", "75", "-c:v", "libx265", "-preset", "veryfast", "-x265-params",
                                "hrd=1:keyint=25:vbv-maxrate=200:vbv-bufsize=100:aud=1:log-level=error", "-b:v", "150k",
                                "-f", "hevc"));
                return Files.readAllBytes(file);
            }

            private static List<Long> unknown(List<HevcHrdVerifier.Nal> nals) {
                return nals.stream().map(nal -> -1L).toList();
            }

            @Test
            @DisplayName("accepts libx265's stream")
            void acceptsReference() throws IOException {
                var nals = HevcHrdVerifier.annexB(x265());
                var report = HevcHrdVerifier.verify(nals, unknown(nals), null);
                assertEquals(75, report.accessUnits());
                assertTrue(Math.abs(report.bitRate() - 200_000) <= 2_000, report.bitRate() + " bits per second");
            }

            @Test
            @DisplayName("rejects an access unit too large to arrive before its removal")
            void rejectsUnderflow() throws IOException {
                var nals = new ArrayList<>(HevcHrdVerifier.annexB(x265()));
                var index = 0;
                for (var i = 0; i < nals.size(); i++) {
                    if (nals.get(i).type() < 32) {
                        index = i;
                        break;
                    }
                }
                nals.add(index + 1, new HevcHrdVerifier.Nal(filler(40_000), 4));
                var violation = assertThrows(HevcHrdVerifier.Violation.class,
                        () -> HevcHrdVerifier.verify(nals, unknown(nals), null));
                assertTrue(violation.getMessage().contains("underflow"), violation.getMessage());
            }

            @Test
            @DisplayName("rejects the encoder's constant bitrate stream without its filler data")
            void rejectsMissingFiller() throws Exception {
                var stream = encode(cbr(300_000).build());
                var nals = new ArrayList<>(stream.nals());
                var display = new ArrayList<>(stream.display());
                for (var i = nals.size() - 1; i >= 0; i--) {
                    if (nals.get(i).type() == HevcNal.FD) {
                        nals.remove(i);
                        display.remove(i);
                    }
                }
                assertThrows(HevcHrdVerifier.Violation.class, () -> HevcHrdVerifier.verify(nals, display, null));
            }

            /** Returns a filler data NAL unit of a payload size. */
            private static byte[] filler(int size) {
                var data = new byte[2 + size + 1];
                data[0] = (byte) (HevcNal.FD << 1);
                data[1] = 1;
                Arrays.fill(data, 2, 2 + size, (byte) 0xFF);
                data[data.length - 1] = (byte) 0x80;
                return data;
            }
        }

        /** Returns every syntax element ffmpeg's trace_headers filter reports, in order, as name and value pairs. */
        static List<String[]> trace(Path file) throws IOException {
            var text = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), List.of("-v", "trace", "-f", "hevc",
                    "-i", file.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
            var pattern = Pattern.compile("\\[trace_headers @ [^\\]]*\\]\\s+\\d+\\s+(\\S+)\\s+[01]+ = (-?\\d+)");
            var values = new ArrayList<String[]>();
            for (var line : text.split("\\R")) {
                var matcher = pattern.matcher(line);
                if (matcher.find()) {
                    values.add(new String[]{matcher.group(1), matcher.group(2)});
                }
            }
            return values;
        }

        static List<Long> values(List<String[]> trace, String name) {
            return trace.stream().filter(entry -> entry[0].equals(name)).map(entry -> Long.parseLong(entry[1])).toList();
        }

        static List<Long> distinct(List<String[]> trace, String name) {
            return values(trace, name).stream().distinct().toList();
        }
    }

    @Nested
    @DisplayName("two-pass rate control")
    class TwoPass {
        private static final int WIDTH = 96;

        private static final int HEIGHT = 64;

        /** A clip of 120 frames whose complexity changes: calm motion, heavy noise, calm again, moderate noise. */
        static List<Picture> varied() {
            var pictures = new ArrayList<Picture>();
            var random = new Random(61);
            for (var i = 0; i < 120; i++) {
                var picture = (YuvPicture) HevcEncoderHarness.copy(HevcEncoderHarness.picture(WIDTH, HEIGHT, i, 62, 8));
                var noise = i < 30 ? 0 : i < 60 ? 40 : i < 90 ? 0 : 12;
                for (var k = 0; noise > 0 && k < picture.y().length; k++) {
                    picture.y()[k] = (byte) Math.clamp((picture.y()[k] & 0xFF) + random.nextInt(2 * noise + 1) - noise,
                            0, 255);
                }
                pictures.add(picture);
            }
            return pictures;
        }

        static HevcEncoderOptions.Builder options(long bitrate) {
            return HevcEncoderOptions.forFile().toBuilder().frameRate(new Rational(30, 1)).bitrate(bitrate)
                    .speed(HevcEncoderSpeed.FAST);
        }

        static HevcFirstPassStats firstPass(HevcEncoderOptions options, List<Picture> pictures)
            throws MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var pass = new HevcFirstPass(WIDTH, HEIGHT, options);
            for (var i = 0; i < pictures.size(); i++) {
                pass.add(new VideoFrame(pictures.get(i), i * 3000L, 3000, false));
            }
            return pass.finish();
        }

        static long bits(HevcEncoderHarness.Encoded encoded) {
            return 8 * encoded.bytes();
        }

        @ParameterizedTest(name = "{0} bits per second")
        @ValueSource(longs = {150_000, 400_000})
        @DisplayName("the second pass lands within 3% of the bitrate times the measured duration")
        void targetSize(long bitrate) throws Exception {
            var pictures = varied();
            var stats = firstPass(options(bitrate).build(), pictures);
            assertEquals(pictures.size(), stats.frameCount());
            assertEquals(Duration.ofSeconds(4), stats.duration());
            var second = options(bitrate).firstPassStats(stats).build();
            var encoded = HevcEncoderHarness.encode(WIDTH, HEIGHT, second, pictures);
            var target = bitrate * 4.0;
            var actual = bits(encoded);
            assertTrue(Math.abs(actual - target) <= 0.03 * target, actual + " bits for a target of " + target);
            assertEquals(pictures.size(), HevcEncoderHarness.decode(encoded).size());
        }

        @Test
        @DisplayName("the second pass lands closer to the target than a single pass, also at another speed and bitrate")
        void closer() throws Exception {
            var pictures = varied();
            var stats = firstPass(options(200_000).build(), pictures);
            var target = 300_000 * 4.0;
            var single = bits(HevcEncoderHarness.encode(WIDTH, HEIGHT, options(300_000)
                    .speed(HevcEncoderSpeed.BALANCED).build(), pictures));
            var dual = bits(HevcEncoderHarness.encode(WIDTH, HEIGHT, options(300_000).speed(HevcEncoderSpeed.BALANCED)
                    .firstPassStats(stats).build(), pictures));
            assertTrue(Math.abs(dual - target) <= 0.03 * target, dual + " bits for a target of " + target);
            assertTrue(Math.abs(dual - target) < Math.abs(single - target), "two-pass " + dual + ", single pass "
                    + single + ", target " + target);
        }

        @Test
        @DisplayName("the statistics serialize, reject corrupt input and must fit the encoder")
        void statistics() throws MediaException, InterruptedException {
            var pictures = varied().subList(0, 20);
            var stats = firstPass(options(200_000).build(), pictures);
            var bytes = stats.toByteArray();
            var restored = HevcFirstPassStats.fromByteArray(bytes);
            assertEquals(stats, restored);
            assertEquals(stats.hashCode(), restored.hashCode());
            assertArrayEquals(bytes, restored.toByteArray());
            assertEquals(WIDTH, restored.width());
            assertEquals(HEIGHT, restored.height());
            assertEquals("HevcFirstPassStats[96x64, frames=20]", restored.toString());
            var truncated = Arrays.copyOf(bytes, bytes.length - 1);
            assertThrows(MediaException.Malformed.class, () -> HevcFirstPassStats.fromByteArray(truncated));
            var magic = bytes.clone();
            magic[0] ^= 1;
            assertThrows(MediaException.Malformed.class, () -> HevcFirstPassStats.fromByteArray(magic));
            var options = options(200_000).firstPassStats(stats).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(WIDTH + 2, HEIGHT, options));
            assertThrows(IllegalArgumentException.class, () -> options(200_000)
                    .rateControl(HevcRateControl.CONSTANT_BITRATE).firstPassStats(stats).build());
            assertThrows(IllegalArgumentException.class, () -> new HevcFirstPass(WIDTH, HEIGHT,
                    options(200_000).realtime(true).build()));
            assertTrue(options.toBuilder().singlePass().build().firstPassStats().isEmpty());
            var pass = new HevcFirstPass(WIDTH, HEIGHT, options(200_000).build());
            pass.add(new VideoFrame(pictures.getFirst(), 0, 3000, false));
            var first = pass.finish();
            assertSame(first, pass.finish());
            assertThrows(IllegalStateException.class, () -> pass.add(new VideoFrame(pictures.get(1), 3000, 3000,
                    false)));
            assertNotEquals(stats, first);
        }
    }
}

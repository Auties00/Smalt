package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.ClosedCaptions;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleReaderOptions;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.Tolerance;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.FramePacking;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;
import com.github.auties00.smalt.video.hevc.HevcDecoder;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import com.github.auties00.smalt.video.hevc.internal.HevcSps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Covers interlaced coding, each frame coded as two field pictures of a field sequence ({@code field_seq_flag},
 * ITU-T H.265 E.2.1, with a picture timing SEI message per field, D.2.3), and the display SEI messages the encoder
 * writes from a frame's side data: ATSC A/53 closed captions in registered user data (D.2.5), the frame packing
 * arrangement (D.2.16) and the display orientation (D.2.17).
 *
 * <p>Field streams are checked against three decoders: Smalt's, which weaves the fields back into frames; the HM
 * reference decoder, which verifies every field's MD5 picture hash and writes woven frames; and ffmpeg, which outputs
 * each field as a picture of half the frame's height. Lossless streams must reproduce their input frames exactly.
 * The SEI messages are read back by Smalt's decoder and, as frame side data, by ffprobe and ffmpeg's showinfo
 * filter; a caption script is read back by Smalt's caption reader and by ffmpeg's {@code cc_dec}.
 */
@DisplayName("HEVC encoder interlaced coding and display SEI messages")
class HevcEncoderFieldSeiTest {
    private static final Tolerance EXACT = Tolerance.exact();

    /** The duration of a frame in the 90 kHz time base, 30 frames per second. */
    private static final long FRAME = 3000;

    /** Encodes frames stamped at 30 frames per second in the 90 kHz time base, each with its side data. */
    private static HevcEncoderHarness.Encoded encode(int width, int height, HevcEncoderOptions options,
                                                     List<? extends Picture> pictures, List<FrameSideData> sides)
            throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = new HevcEncoder(width, height, options)) {
            for (var i = 0; i < pictures.size(); i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * FRAME, FRAME, false, sides.get(i)),
                        packets::add);
            }
            Codecs.finish(encoder, packets::add);
            return new HevcEncoderHarness.Encoded(packets, encoder.codecConfig().orElse(null), options);
        }
    }

    /** Returns the top (parity 0) or bottom (parity 1) field of a 4:2:0 or 4:4:4 picture as raw planes. */
    private static byte[] field(Picture picture, int parity) {
        var out = new ByteArrayOutputStream();
        switch (picture) {
            case YuvPicture p -> {
                for (var y = parity; y < p.height(); y += 2) {
                    out.write(p.y(), y * p.yStride(), p.width());
                }
                for (var plane : List.of(p.u(), p.v())) {
                    for (var y = parity; y < p.chromaHeight(); y += 2) {
                        out.write(plane, y * p.uvStride(), p.chromaWidth());
                    }
                }
            }
            case Yuv16Picture p -> {
                for (var y = parity; y < p.height(); y += 2) {
                    shorts(out, p.y(), y * p.yStride(), p.width());
                }
                for (var plane : List.of(p.u(), p.v())) {
                    for (var y = parity; y < p.chromaHeight(); y += 2) {
                        shorts(out, plane, y * p.uvStride(), p.chromaWidth());
                    }
                }
            }
            default -> throw new IllegalStateException("unexpected picture " + picture);
        }
        return out.toByteArray();
    }

    private static void shorts(ByteArrayOutputStream out, short[] plane, int offset, int count) {
        for (var x = 0; x < count; x++) {
            out.write(plane[offset + x]);
            out.write(plane[offset + x] >> 8);
        }
    }

    /** Returns the raw fields of decoded frames in coding order: the first field of each frame, then the second. */
    private static byte[] fields(List<VideoFrame> frames, FieldOrder order) {
        var out = new ByteArrayOutputStream();
        var first = order == FieldOrder.BOTTOM_FIRST ? 1 : 0;
        for (var frame : frames) {
            out.writeBytes(field(frame.picture(), first));
            out.writeBytes(field(frame.picture(), 1 - first));
        }
        return out.toByteArray();
    }

    /** Returns the parsed sequence parameter set of an Annex B stream. */
    private static HevcSps sps(byte[] annexB) {
        for (var unit : units(annexB)) {
            if (((unit[0] >> 1) & 0x3F) != HevcNal.SPS) {
                continue;
            }
            var rbsp = NalUnits.unescape(unit, 2, unit.length - 2);
            var reader = new H264BitReader();
            reader.init(Arrays.copyOf(rbsp, rbsp.length + H264BitReader.PADDING), 0, rbsp.length);
            try {
                return HevcSps.parse(reader);
            } catch (com.github.auties00.smalt.exception.MediaException exception) {
                fail("the sequence parameter set does not parse", exception);
            }
        }
        throw new AssertionError("no sequence parameter set");
    }

    /** Returns the {@code pic_struct} of the picture timing SEI message of every access unit of a packet list. */
    private static List<Integer> picStructs(List<Packet> packets) {
        var structs = new ArrayList<Integer>();
        for (var packet : packets) {
            var found = -1;
            for (var unit : units(packet.data())) {
                if (((unit[0] >> 1) & 0x3F) != HevcNal.PREFIX_SEI) {
                    continue;
                }
                var rbsp = NalUnits.unescape(unit, 2, unit.length - 2);
                // a picture timing message (payloadType 1, payloadSize 1) comes first in the picture's SEI
                if (rbsp.length >= 3 && rbsp[0] == 1 && rbsp[1] == 1) {
                    found = (rbsp[2] & 0xFF) >> 4;
                    assertEquals(0b0001, rbsp[2] & 0x0F, "source_scan_type 0, duplicate_flag 0, alignment bit");
                }
            }
            structs.add(found);
        }
        return structs;
    }

    /** Splits an Annex B stream into its NAL units. */
    private static List<byte[]> units(byte[] stream) {
        var units = new ArrayList<byte[]>();
        var start = -1;
        for (var i = 0; i + 3 <= stream.length; i++) {
            if (stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1) {
                if (start >= 0) {
                    var end = i;
                    while (end > start && stream[end - 1] == 0) {
                        end--;
                    }
                    units.add(Arrays.copyOfRange(stream, start, end));
                }
                start = i + 3;
                i += 2;
            }
        }
        if (start >= 0) {
            units.add(Arrays.copyOfRange(stream, start, stream.length));
        }
        return units;
    }

    /**
     * Runs ffprobe on an Annex B stream and returns the side data it reports for each frame in output order, one
     * string per frame, empty for a frame without side data.
     */
    private static List<String> ffprobeSideData(String name, byte[] annexB) {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var file = HevcEncoderHarness.write(name + ".hevc", annexB);
        var result = Oracle.execute(Oracle.Tool.FFPROBE, Duration.ofMinutes(2), null, List.of("-v", "error",
                "-f", "hevc", "-show_frames", "-show_entries", "frame=side_data_list", "-of", "compact=p=0:nk=0",
                file.toString()));
        assertEquals(0, result.exitCode(), name + ": ffprobe failed: " + result.stderr());
        assertEquals("", result.stderr().strip(), name + ": ffprobe reported problems");
        return new String(result.stdout(), StandardCharsets.UTF_8).lines().toList();
    }

    /**
     * Decodes an Annex B stream with ffmpeg through the showinfo filter, without applying the display matrix, and
     * returns the side data lines it logs for each frame in output order.
     */
    private static List<String> showinfo(String name, byte[] annexB) {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var file = HevcEncoderHarness.write(name + ".hevc", annexB);
        var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), null, List.of("-hide_banner",
                "-v", "info", "-noautorotate", "-f", "hevc", "-i", file.toString(), "-vf", "showinfo", "-f", "null",
                "-"));
        assertEquals(0, result.exitCode(), name + ": ffmpeg failed: " + result.stderr());
        var frames = new ArrayList<String>();
        for (var line : result.stderr().lines().toList()) {
            if (!line.contains("Parsed_showinfo")) {
                continue;
            }
            if (Pattern.compile("\\] n: *\\d+ ").matcher(line).find()) {
                frames.add("");
            } else if (line.contains("side data - ") && !frames.isEmpty()) {
                frames.set(frames.size() - 1, frames.getLast() + line.substring(line.indexOf("side data - ")) + "\n");
            }
        }
        return frames;
    }

    /** Returns the first two rows of the display matrix ffprobe reports in a frame's side data. */
    private static List<Integer> displayMatrix(String line) {
        var matcher = Pattern.compile("displaymatrix=\\\\n00000000: *(-?\\d+) +(-?\\d+) +(-?\\d+)\\\\n"
                + "00000001: *(-?\\d+) +(-?\\d+) +(-?\\d+)").matcher(line);
        assertTrue(matcher.find(), line);
        var values = new ArrayList<Integer>();
        for (var group = 1; group <= 6; group++) {
            values.add(Integer.parseInt(matcher.group(group)));
        }
        return values;
    }

    static Stream<Arguments> orders() {
        return Stream.of(Arguments.of(FieldOrder.TOP_FIRST, 0), Arguments.of(FieldOrder.BOTTOM_FIRST, 0),
                Arguments.of(FieldOrder.TOP_FIRST, 2), Arguments.of(FieldOrder.BOTTOM_FIRST, 3));
    }

    @Nested
    @DisplayName("interlaced coding")
    class Interlaced {
        @ParameterizedTest(name = "{0} with {1} B pictures")
        @MethodSource("com.github.auties00.smalt.video.hevc.encoder.HevcEncoderFieldSeiTest#orders")
        @DisplayName("lossless field streams decode to their input frames in Smalt and HM, to their fields in ffmpeg")
        void lossless(FieldOrder order, int bFrames) throws Exception {
            var options = HevcEncoderOptions.builder().fieldOrder(order).lossless(true).bFrames(bFrames)
                    .keyframeInterval(4).pictureHash(HevcPictureHash.MD5).build();
            var width = 48;
            var height = 44;
            var pictures = HevcEncoderHarness.sequence(width, height, 7, 21);
            var name = "fields-lossless-" + order + "-" + bFrames;
            var encoded = encode(width, height, options, pictures, sides(pictures.size()));
            var decoded = HevcEncoderHarness.decode(encoded);
            assertEquals(pictures.size(), decoded.size(), name + ": frames");
            for (var i = 0; i < pictures.size(); i++) {
                EXACT.assertWithin(name + ": frame " + i, HevcEncoderHarness.raw(pictures.get(i)),
                        HevcEncoderHarness.raw(decoded.get(i).picture()));
                assertEquals(order, decoded.get(i).sideData().fieldOrder().orElseThrow(), name + ": field order");
                assertEquals(i * FRAME, decoded.get(i).pts(), name + ": timestamp of frame " + i);
                assertEquals(FRAME, decoded.get(i).duration(), name + ": duration of frame " + i);
            }
            var reference = HevcEncoderHarness.ffmpeg(name, encoded.annexB(), "yuv420p");
            EXACT.assertWithin(name + ": ffmpeg fields", fields(decoded, order), reference);
            hm(name, encoded, HevcEncoderHarness.raw(decoded), 2 * pictures.size());
        }

        @ParameterizedTest(name = "{0} with {1} B pictures")
        @MethodSource("com.github.auties00.smalt.video.hevc.encoder.HevcEncoderFieldSeiTest#orders")
        @DisplayName("lossy field streams decode alike in Smalt, HM and ffmpeg and keep their quality")
        void lossy(FieldOrder order, int bFrames) throws Exception {
            var options = HevcEncoderOptions.builder().fieldOrder(order).bitDepth(10).profile(HevcProfile.MAIN_10)
                    .rateControl(HevcRateControl.CONSTANT_QUALITY).quality(26).bFrames(bFrames).keyframeInterval(5)
                    .pictureHash(HevcPictureHash.MD5).build();
            var width = 64;
            var height = 52;
            var pictures = HevcEncoderHarness.sequence(width, height, 8, 4, 10);
            var name = "fields-lossy-" + order + "-" + bFrames;
            var encoded = encode(width, height, options, pictures, sides(pictures.size()));
            var decoded = HevcEncoderHarness.decode(encoded);
            assertEquals(pictures.size(), decoded.size(), name + ": frames");
            for (var i = 0; i < pictures.size(); i++) {
                assertTrue(HevcEncoderHarness.psnr(decoded.get(i).picture(), pictures.get(i)) > 34,
                        name + ": luma PSNR of " + i);
            }
            var reference = HevcEncoderHarness.ffmpeg(name, encoded.annexB(), "yuv420p10le");
            EXACT.assertWithin(name + ": ffmpeg fields", fields(decoded, order), reference);
            hm(name, encoded, HevcEncoderHarness.raw(decoded), 2 * pictures.size());
        }

        /** Decodes a stream with TAppDecoder, which must verify every hash and write Smalt's woven frames. */
        private static void hm(String name, HevcEncoderHarness.Encoded encoded, byte[] expected, int pictures) {
            Oracle.assume(Oracle.Tool.HMDEC);
            var stream = HevcEncoderHarness.write(name + ".hevc", encoded.annexB());
            var output = stream.resolveSibling(name + "-hm.yuv");
            var result = Oracle.execute(Oracle.find(Oracle.Tool.HMDEC).orElseThrow(), Duration.ofMinutes(5), null,
                    List.of("-b", stream.toString(), "-o", output.toString(), "-d", "0"));
            var log = new String(result.stdout(), StandardCharsets.UTF_8);
            assertEquals(0, result.exitCode(), name + ": TAppDecoder failed: " + log + result.stderr());
            assertFalse(log.contains("ERROR"), name + ": " + log);
            var verified = log.lines().filter(line -> line.startsWith("POC") && line.contains(",(OK)]")).count();
            assertEquals(pictures, verified, name + ": verified hashes in " + log);
            try {
                EXACT.assertWithin(name + ": TAppDecoder", Files.readAllBytes(output), expected);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        @Test
        @DisplayName("each field is a packet with its own timestamp and pic_struct, only first fields are IDR pictures")
        void packets() throws Exception {
            var options = HevcEncoderOptions.builder().fieldOrder(FieldOrder.BOTTOM_FIRST).bFrames(0)
                    .keyframeInterval(3).packetFormat(HevcPacketFormat.ANNEX_B).build();
            var pictures = HevcEncoderHarness.sequence(32, 24, 6, 2);
            var packets = new ArrayList<Packet>();
            try (var encoder = new HevcEncoder(32, 24, options)) {
                assertEquals(24, encoder.height());
                for (var i = 0; i < pictures.size(); i++) {
                    if (i == 4) {
                        encoder.requestKeyframe();
                    }
                    Codecs.encode(encoder,
                            new VideoFrame(pictures.get(i), i * FRAME + (i == 5 ? 1 : 0), i == 5 ? 0 : FRAME,
                            false), packets::add);
                }
                Codecs.finish(encoder, packets::add);
            }
            assertEquals(12, packets.size());
            for (var i = 0; i < 6; i++) {
                var first = packets.get(2 * i);
                var second = packets.get(2 * i + 1);
                var pts = i * FRAME + (i == 5 ? 1 : 0);
                assertEquals(pts, first.pts(), "first field of " + i);
                // a frame without a duration takes the nominal field duration, 1/60 s
                assertEquals(pts + FRAME / 2, second.pts(), "second field of " + i);
                assertEquals(i == 0 || i == 3 || i == 4, first.flags().contains(PacketFlag.KEY), "IDR of " + i);
                assertFalse(second.flags().contains(PacketFlag.KEY), "second field of " + i);
            }
            var structs = picStructs(packets);
            for (var i = 0; i < structs.size(); i++) {
                assertEquals(i % 2 == 0 ? 2 : 1, structs.get(i), "pic_struct of picture " + i);
            }
            var stream = new ByteArrayOutputStream();
            packets.forEach(packet -> stream.writeBytes(packet.data()));
            var sps = sps(stream.toByteArray());
            // a field of 12 rows, coded as 16 and cropped by the conformance window
            assertEquals(16, sps.height, "pic_height_in_luma_samples of a field");
            assertEquals(4, sps.cropBottom, "bottom conformance window offset of a field");
            assertTrue(sps.fieldSeq, "field_seq_flag");
            assertTrue(sps.frameFieldInfoPresent, "frame_field_info_present_flag");
            // the timing information holds the field rate: 60 fields per second
            assertEquals(60.0, (double) sps.timeScale / sps.numUnitsInTick, 1e-9);
        }

        @Test
        @DisplayName("the profile_tier_level signals an interlaced source that is not frame-only")
        void sourceFlags() throws Exception {
            var interlaced = HevcEncoderHarness.encode(32, 16, HevcEncoderOptions.builder()
                    .fieldOrder(FieldOrder.TOP_FIRST).build(), HevcEncoderHarness.sequence(32, 16, 1, 1));
            var progressive = HevcEncoderHarness.encode(32, 16, HevcEncoderOptions.builder().build(),
                    HevcEncoderHarness.sequence(32, 16, 1, 1));
            // general_progressive_source_flag, general_interlaced_source_flag, general_non_packed_constraint_flag
            // and general_frame_only_constraint_flag, the first four of the 48 constraint bits
            assertEquals(0b0100, (interlaced.config()[6] & 0xFF) >> 4);
            assertEquals(0b1001, (progressive.config()[6] & 0xFF) >> 4);
            assertFalse(sps(progressive.annexB()).fieldSeq, "field_seq_flag of a progressive stream");
        }

        @Test
        @DisplayName("RGB frames are split into fields before their conversion and come back exactly when lossless")
        void rgb() throws Exception {
            var width = 26;
            var height = 18;
            var random = new Random(9);
            var frames = new ArrayList<Picture>();
            for (var f = 0; f < 3; f++) {
                var rgba = RgbaPicture.allocate(width, height, false);
                random.nextBytes(rgba.pixels());
                frames.add(rgba);
            }
            var color = ColorInfo.JPEG.withMatrix(MatrixCoefficients.IDENTITY);
            var options = HevcEncoderOptions.builder().profile(HevcProfile.MAIN_444).chromaFormat(ChromaFormat.YUV444)
                    .color(color).lossless(true).fieldOrder(FieldOrder.TOP_FIRST).bFrames(1)
                    .pictureHash(HevcPictureHash.MD5).build();
            var decoded = HevcEncoderHarness.decode(encode(width, height, options, frames, sides(frames.size())));
            assertEquals(frames.size(), decoded.size());
            for (var f = 0; f < frames.size(); f++) {
                var rgba = (RgbaPicture) frames.get(f);
                var picture = (YuvPicture) decoded.get(f).picture();
                assertEquals(height, picture.height());
                for (var y = 0; y < height; y++) {
                    for (var x = 0; x < width; x++) {
                        var at = y * rgba.stride() + x * 4;
                        assertEquals(rgba.pixels()[at + 1], picture.y()[y * picture.yStride() + x], "G at " + x + "," + y);
                        assertEquals(rgba.pixels()[at + 2], picture.u()[y * picture.uvStride() + x], "B at " + x + "," + y);
                        assertEquals(rgba.pixels()[at], picture.v()[y * picture.uvStride() + x], "R at " + x + "," + y);
                    }
                }
            }
        }

        @Test
        @DisplayName("odd frame heights and interlaced still pictures are rejected")
        void validation() {
            var options = HevcEncoderOptions.builder().fieldOrder(FieldOrder.TOP_FIRST).build();
            assertThrows(IllegalArgumentException.class, () -> new HevcEncoder(32, 17, options));
            assertThrows(IllegalArgumentException.class, () -> HevcEncoderOptions.forStillPicture().toBuilder()
                    .fieldOrder(FieldOrder.BOTTOM_FIRST).build());
            assertThrows(NullPointerException.class, () -> HevcEncoderOptions.builder().fieldOrder(null));
            try (var encoder = new HevcEncoder(32, 18, options)) {
                assertEquals(18, encoder.height());
                assertThrows(IllegalArgumentException.class, () -> Codecs.encode(encoder, new VideoFrame(
                        HevcEncoderHarness.picture(32, 9, 0, 1, 8), 0, FRAME, false), packet -> {
                }));
            }
        }
    }

    /** Returns side data of nothing for a number of frames. */
    private static List<FrameSideData> sides(int count) {
        return java.util.Collections.nCopies(count, FrameSideData.NONE);
    }

    /** Returns {@code count} caption constructs, three bytes each, starting at a seed. */
    private static byte[] captions(int count, int seed) {
        var data = new byte[3 * count];
        for (var i = 0; i < count; i++) {
            // cc_valid 1, cc_type 0 (NTSC line 21 field 1) and two odd-parity characters
            data[3 * i] = (byte) 0xFC;
            data[3 * i + 1] = (byte) (0x80 | ((seed + i) & 0x7F));
            data[3 * i + 2] = (byte) (0x80 | ((seed + 2 * i) & 0x7F));
        }
        return data;
    }

    @Nested
    @DisplayName("SEI messages")
    class Sei {
        @ParameterizedTest(name = "{0}")
        @EnumSource(HevcPacketFormat.class)
        @DisplayName("closed captions, frame packing and orientation come back from Smalt's decoder and ffprobe")
        void sideData(HevcPacketFormat format) throws Exception {
            var pictures = HevcEncoderHarness.sequence(40, 24, 6, 8);
            var packing = new FramePacking(FramePacking.Arrangement.SIDE_BY_SIDE, FramePacking.Interpretation.FRAME0_LEFT);
            var sides = List.of(
                    FrameSideData.builder().closedCaptions(captions(40, 3)).build(),
                    FrameSideData.NONE,
                    FrameSideData.builder().framePacking(packing).orientation(Orientation.ROTATE_90).build(),
                    FrameSideData.builder().closedCaptions(captions(2, 50)).orientation(Orientation.FLIP_HORIZONTAL)
                            .build(),
                    FrameSideData.builder().framePacking(new FramePacking(FramePacking.Arrangement.TOP_BOTTOM,
                            FramePacking.Interpretation.FRAME0_RIGHT)).build(),
                    FrameSideData.NONE);
            var options = HevcEncoderOptions.builder().packetFormat(format).bFrames(2)
                    .pictureHash(HevcPictureHash.MD5).build();
            var encoded = encode(40, 24, options, pictures, sides);
            var decoded = HevcEncoderHarness.decode(encoded);
            assertEquals(sides.size(), decoded.size());
            for (var i = 0; i < sides.size(); i++) {
                var expected = sides.get(i);
                var actual = decoded.get(i).sideData();
                assertArrayEquals(expected.closedCaptions().orElse(null), actual.closedCaptions().orElse(null),
                        "captions of " + i);
                assertEquals(expected.framePacking(), actual.framePacking(), "frame packing of " + i);
                assertEquals(expected.orientation(), actual.orientation(), "orientation of " + i);
            }
            // ffmpeg reports the captions as A53 side data, the arrangement as stereo 3D side data and the
            // orientation as a display matrix (16.16 fixed point, in ffmpeg's convention of transforming the
            // coordinates of the decoded picture into those of the displayed one): a quarter turn clockwise is
            // {0, 1; -1, 0}, a horizontal flip {-1, 0; 0, 1}. ffmpeg lets the orientation and the arrangement persist
            // beyond the picture of a message that applies to that picture only, so frames 1 and 5 report none only
            // thanks to the cancel messages the encoder writes after them.
            var probed = ffprobeSideData("sei-" + format, encoded.annexB());
            assertEquals(sides.size(), probed.size(), String.join("\n", probed));
            assertTrue(probed.get(0).contains("ATSC A53 Part 4 Closed Captions"), probed.get(0));
            assertEquals("", probed.get(1));
            assertEquals(List.of(0, 65536, 0, -65536, 0, 0), displayMatrix(probed.get(2)));
            assertEquals(List.of(-65536, 0, 0, 0, 65536, 0), displayMatrix(probed.get(3)));
            assertTrue(probed.get(3).contains("ATSC A53 Part 4 Closed Captions"), probed.get(3));
            assertFalse(probed.get(4).contains("displaymatrix"), probed.get(4));
            assertEquals("", probed.get(5));
            var shown = showinfo("sei-showinfo-" + format, encoded.annexB());
            assertEquals(sides.size(), shown.size(), String.join("\n", shown));
            assertTrue(shown.get(0).contains("ATSC A53 Part 4 Closed Captions: (120 bytes)"), shown.get(0));
            assertEquals("", shown.get(1));
            assertTrue(shown.get(2).contains("Stereo 3D: type - side by side, view - packed"), shown.get(2));
            assertTrue(shown.get(3).contains("ATSC A53 Part 4 Closed Captions: (6 bytes)"), shown.get(3));
            assertFalse(shown.get(3).contains("Stereo 3D"), shown.get(3));
            assertTrue(shown.get(4).contains("Stereo 3D: type - top and bottom (inverted), view - packed"),
                    shown.get(4));
            assertEquals("", shown.get(5));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(FieldOrder.class)
        @DisplayName("a caption script comes back from the packets, Smalt's decoder, the caption reader and cc_dec")
        void captionScript(FieldOrder order) throws Exception {
            var frames = new CaptionScript().command(2, 1, 0x20).command(4, 1, 0x2E).preamble(6, 1, 15, 0)
                    .text(8, 1, "Encoded by Smalt").command(20, 1, 0x2F).command(50, 1, 0x2C).build(60, 2);
            // 30000/1001 frames per second in the 90 kHz time base, so that each field has its own timestamp
            var duration = 3003L;
            var options = HevcEncoderOptions.builder().frameRate(new Rational(30_000, 1001)).fieldOrder(order)
                    .bFrames(2).build();
            var packets = new ArrayList<Packet>();
            VideoTrack track;
            try (var encoder = new HevcEncoder(64, 48, options)) {
                track = VideoTrack.builder().id(1).codec(Codec.HEVC).timeBase(encoder.timeBase()).width(64)
                        .height(48).codecConfig(encoder.codecConfig().orElseThrow()).build();
                for (var index = 0; index < frames.length; index++) {
                    var side = FrameSideData.builder().closedCaptions(frames[index]).build();
                    Codecs.encode(encoder,
                            new VideoFrame(HevcEncoderHarness.picture(64, 48, index, 3, 8), index * duration,
                            duration, false, side), packets::add);
                }
                Codecs.finish(encoder, packets::add);
            }
            assertEquals(frames.length * (order.isInterlaced() ? 2 : 1), packets.size());
            for (var packet : packets) {
                // the second field of a frame carries no captions
                var first = packet.pts() % duration == 0;
                var expected = first ? frames[(int) (packet.pts() / duration)] : new byte[0];
                assertArrayEquals(expected, ClosedCaptions.ccData(track, packet), "packet " + packet.pts());
            }
            var output = MediaSink.memory();
            try (var muxer = new MatroskaMuxer(output)) {
                muxer.addTrack(track);
                Throwing.forEach(packets, packet -> muxer.writePacket(packet.withTrackId(track.id())));
                muxer.finish();
            }
            var file = HevcEncoderHarness.write("captions-" + order + ".mkv", output.toByteArray());
            var decoded = new ArrayList<VideoFrame>();
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file));
                 var decoder = new HevcDecoder((VideoTrack) demuxer.tracks().getFirst())) {
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    Codecs.decode(decoder, packet, decoded::add);
                }
                Codecs.finish(decoder, decoded::add);
            }
            assertEquals(frames.length, decoded.size());
            for (var index = 0; index < decoded.size(); index++) {
                assertArrayEquals(frames[index], decoded.get(index).sideData().closedCaptions().orElseThrow(),
                        "frame " + index);
            }
            var cues = Subtitles.read(MediaSource.of(file), SubtitleReaderOptions.builder().embeddedCaptions(true)
                    .build());
            assertEquals(List.of("Encoded by Smalt"), cues.stream()
                    .map(cue -> Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP)).toList());
            Oracle.assume(Oracle.Tool.FFMPEG);
            var srt = file.resolveSibling("captions-" + order + ".srt");
            var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), null, List.of("-hide_banner",
                    "-loglevel", "error", "-y", "-f", "lavfi", "-i", "movie=" + file.toAbsolutePath().toString()
                            .replace('\\', '/').replace(":", "\\\\:") + "[out0+subcc]", "-map", "0:1", srt.toString()));
            assertEquals(0, result.exitCode(), "ffmpeg failed: " + result.stderr());
            try {
                assertTrue(Files.readString(srt).contains("Encoded by Smalt"), Files.readString(srt));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Orientation.class)
        @DisplayName("every orientation comes back from Smalt's decoder")
        void orientations(Orientation orientation) throws Exception {
            var pictures = HevcEncoderHarness.sequence(24, 16, 1, 5);
            var side = FrameSideData.builder().orientation(orientation).build();
            var decoded = HevcEncoderHarness.decode(encode(24, 16, HevcEncoderOptions.builder().build(), pictures,
                    List.of(side)));
            assertEquals(orientation, decoded.getFirst().sideData().orientation().orElseThrow());
        }

        @Test
        @DisplayName("the captions of an interlaced frame travel once, with its first field")
        void interlacedCaptions() throws Exception {
            var pictures = HevcEncoderHarness.sequence(32, 20, 3, 6);
            var data = captions(20, 7);
            var sides = List.of(FrameSideData.builder().closedCaptions(data).orientation(Orientation.ROTATE_180)
                    .build(), FrameSideData.NONE, FrameSideData.builder().closedCaptions(data).build());
            var options = HevcEncoderOptions.builder().fieldOrder(FieldOrder.TOP_FIRST).bFrames(0).build();
            var decoded = HevcEncoderHarness.decode(encode(32, 20, options, pictures, sides));
            assertEquals(3, decoded.size());
            assertArrayEquals(data, decoded.get(0).sideData().closedCaptions().orElseThrow());
            assertEquals(Orientation.ROTATE_180, decoded.get(0).sideData().orientation().orElseThrow());
            assertTrue(decoded.get(1).sideData().closedCaptions().isEmpty());
            assertTrue(decoded.get(1).sideData().orientation().isEmpty());
            assertArrayEquals(data, decoded.get(2).sideData().closedCaptions().orElseThrow());
        }
    }

}

package com.github.auties00.smalt.video.hevc;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.internal.nal.DolbyVisionRpu;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.internal.sei.MetadataSeiCases;
import com.github.auties00.smalt.internal.sei.SeiWriter;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.DolbyVisionRpus;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.PanScan;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the distribution metadata the HEVC decoder reports as frame side data: HDR10+, active format, bar data,
 * pan-scan rectangles and time codes on x265 streams with the messages inserted (see {@link MetadataSeiCases}), the
 * pan-scan and time code messages against what HM's TAppDecoder parses, and the Dolby Vision reference processing
 * units of ffmpeg's FATE samples, of dovi_tool's sample (against dovi_tool's own extraction) and of x265 streams
 * built with {@code --dolby-vision-rpu}.
 */
@DisplayName("HEVC distribution metadata")
class HevcMetadataSeiTest {
    private static List<VideoFrame> decode(byte[] stream) throws Exception {
        return HevcSeiTest.decode(stream, HevcDecoderOptions.defaults(), new ArrayList<>());
    }

    private static byte[] stream(int frames, String parameters) {
        return Fixtures.read(HevcSeiTest.x265("64x64", frames, "yuv420p", parameters));
    }

    /** An x265 stream at 30000/1001 frames per second, whose time codes count 30 frames per second. */
    private static byte[] ntsc(int frames) {
        return Fixtures.read(Fixtures.ffmpeg("hevc", List.of("-f", "lavfi", "-i", "testsrc2=size=64x64:rate=30000/1001"),
                List.of("-frames:v", Integer.toString(frames), "-c:v", "libx265", "-x265-params",
                        "log-level=error:bframes=0", "-f", "hevc")));
    }

    @Test
    @DisplayName("HDR10+, active format and bar data apply to their picture, pan-scan follows its persistence")
    void perPicture() throws Exception {
        MetadataSeiCases.perPicture(true, stream(6, "bframes=0:keyint=6:min-keyint=6:scenecut=0"),
                HevcMetadataSeiTest::decode);
    }

    @Test
    @DisplayName("the active format and HDR10+ of each picture follow it into output order as ffprobe reports them")
    void outputOrder() throws Exception {
        MetadataSeiCases.outputOrderMatchesFfprobe(true, stream(12, "bframes=3:b-adapt=0:keyint=12:scenecut=0"),
                bytes -> HevcSeiTest.write("metadata-order.hevc", bytes), HevcMetadataSeiTest::decode);
    }

    @Test
    @DisplayName("time code messages match ffprobe and the specification")
    void timecodes() throws Exception {
        MetadataSeiCases.timecodesMatchFfprobe(true, ntsc(6), bytes -> HevcSeiTest.write("metadata-time.hevc", bytes),
                HevcMetadataSeiTest::decode);
    }

    @Test
    @DisplayName("random payloads never break decoding")
    void randomPayloads() throws Exception {
        MetadataSeiCases.randomPayloads(true, stream(4, "bframes=1"), HevcMetadataSeiTest::decode);
    }

    @Test
    @DisplayName("pan-scan rectangles and time codes are those HM's TAppDecoder parses")
    void matchesHm() throws Exception {
        var clean = ntsc(5);
        var stream = SeiWriter.insert(clean, true, true, picture -> {
            var rectangles = new int[picture % 3 + 1][];
            for (var r = 0; r < rectangles.length; r++) {
                rectangles[r] = new int[]{picture * 16 + r, -picture - r, 3 * r, -2 * picture};
            }
            var clock = picture == 2
                    ? new MetadataSeiCases.Clock(0, false, picture, 30 + picture, -1, -1, false)
                    : MetadataSeiCases.Clock.full(picture % 2 == 0 ? 0 : 4, picture == 3, 10 + picture, 1,
                    picture + 1, 23);
            return List.of(SeiWriter.nal(true, List.<Object[]>of(
                    new Object[]{2, MetadataSeiCases.panScan(true, picture, false, rectangles)},
                    new Object[]{136, MetadataSeiCases.timeCode(clock)})));
        });
        var messages = hmMessages(stream);
        var panScans = messages.stream().filter(m -> m.name().startsWith("Pan-scan rectangle")).toList();
        var timeCodes = messages.stream().filter(m -> m.name().startsWith("Time code")).toList();
        var frames = decode(stream);
        assertEquals(5, frames.size());
        assertEquals(5, panScans.size());
        assertEquals(5, timeCodes.size());
        for (var i = 0; i < frames.size(); i++) {
            var side = frames.get(i).sideData();
            var hm = panScans.get(i).values();
            var count = Integer.parseInt(hm.get("pan_scan_cnt_minus1").getFirst()) + 1;
            var expected = new ArrayList<PanScan.Rectangle>();
            for (var r = 0; r < count; r++) {
                expected.add(new PanScan.Rectangle(Integer.parseInt(hm.get("pan_scan_rect_left_offset[i]").get(r)),
                        Integer.parseInt(hm.get("pan_scan_rect_right_offset[i]").get(r)),
                        Integer.parseInt(hm.get("pan_scan_rect_top_offset[i]").get(r)),
                        Integer.parseInt(hm.get("pan_scan_rect_bottom_offset[i]").get(r))));
            }
            assertEquals(new PanScan(expected), side.panScan().orElseThrow(), "pan-scan of frame " + i);
            var time = timeCodes.get(i).values();
            var timecode = side.timecodes().getFirst();
            assertEquals(1, side.timecodes().size());
            assertEquals(Integer.parseInt(time.get("n_frames").getFirst()), timecode.frames(), "frames of " + i);
            if (time.containsKey("seconds_value")) {
                assertEquals(Integer.parseInt(time.get("seconds_value").getFirst()), timecode.seconds(), "s of " + i);
            }
            if (time.containsKey("minutes_value")) {
                assertEquals(Integer.parseInt(time.get("minutes_value").getFirst()), timecode.minutes(), "m of " + i);
            }
            if (time.containsKey("hours_value")) {
                assertEquals(Integer.parseInt(time.get("hours_value").getFirst()), timecode.hours(), "h of " + i);
            }
            assertEquals("4".equals(time.get("counting_type").getFirst()), timecode.dropFrame(), "drop of " + i);
            assertEquals(30, timecode.framesPerSecond());
        }
        // the third timestamp carries its seconds only: the minutes and hours are those of the second
        assertEquals(new Timecode(23, 2, 32, 2, 30, false), frames.get(2).sideData().timecodes().getFirst());
    }

    /** A message HM's decoder printed: its title line and its values by name, in order. */
    private record HmMessage(String name, Map<String, List<String>> values) {
    }

    /** Decodes a stream with HM's TAppDecoder and returns the SEI messages it parsed, in decoding order. */
    private static List<HmMessage> hmMessages(byte[] stream) {
        Oracle.assume(Oracle.Tool.HMDEC);
        var file = HevcSeiTest.write("metadata-hm.hevc", stream);
        var dump = file.resolveSibling("metadata-hm-sei.txt");
        var result = Oracle.execute(Oracle.find(Oracle.Tool.HMDEC).orElseThrow(), Duration.ofMinutes(2), null,
                List.of("-b", file.toString(), "--OutputDecodedSEIMessagesFilename=" + dump));
        assertEquals(0, result.exitCode(), "TAppDecoder failed: " + new String(result.stdout(), StandardCharsets.UTF_8));
        List<String> lines;
        try {
            lines = Files.readAllLines(dump);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        var messages = new ArrayList<HmMessage>();
        Map<String, List<String>> values = null;
        for (var line : lines) {
            if (line.startsWith("---")) {
                continue;
            }
            if (!line.startsWith(" ")) {
                values = new HashMap<>();
                messages.add(new HmMessage(line.trim(), values));
                continue;
            }
            var colon = line.lastIndexOf(':');
            if (values != null && colon > 0) {
                values.computeIfAbsent(line.substring(0, colon).trim(), _ -> new ArrayList<>())
                        .add(line.substring(colon + 1).trim());
            }
        }
        return messages;
    }

    /** The packets of the video track of a hosted vector, in decoding order. */
    private record Stream(VideoTrack track, List<Packet> packets) {
    }

    private static Stream read(String vector) throws InterruptedException {
        return read(vector, 0);
    }

    /** Reads the packets of the video track of a vector with the given index among its video tracks. */
    private static Stream read(String vector, int video) throws InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Files.readAllBytes(Conformance.vector(vector))))) {
            var track = (VideoTrack) demuxer.tracks().stream().filter(VideoTrack.class::isInstance).skip(video)
                    .findFirst().orElseThrow();
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    packets.add(packet);
                }
            }
            return new Stream(track, packets);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static List<VideoFrame> decode(Stream stream) throws Exception {
        var frames = new ArrayList<VideoFrame>();
        // the enhancement layer stream of a dual-stream profile 7 file is declared as Dolby Vision without a base layer
        var options = HevcDecoderOptions.builder().dolbyVisionBaseLayer(true).build();
        try (var decoder = new HevcDecoder(stream.track(), options)) {
            for (var packet : stream.packets()) {
                Codecs.decode(decoder, packet, frames::add);
            }
            Codecs.finish(decoder, frames::add);
        }
        return frames;
    }

    /**
     * Returns the reference processing unit of each access unit by presentation timestamp, read from the NAL units of
     * type 62 the container carries (length-prefixed or Annex B), emulation prevention and trailing zeros removed.
     */
    private static Map<Long, String> containerRpus(Stream stream) {
        var rpus = new HashMap<Long, String>();
        for (var packet : stream.packets()) {
            var data = packet.data();
            var annexB = data.length > 3 && data[0] == 0 && data[1] == 0 && (data[2] == 1 || data[2] == 0 && data[3] == 1);
            var units = annexB ? SeiWriter.nalUnits(data) : DolbyVisionRpus.rpuNals(data);
            for (var unit : units) {
                if (((unit[0] >> 1) & 0x3F) == 62) {
                    rpus.put(packet.pts(), HexFormat.of().formatHex(unescape(unit, 2)));
                }
            }
        }
        return rpus;
    }

    private static byte[] unescape(byte[] data, int from) {
        var payload = NalUnits.unescape(data, from, data.length - from);
        var end = payload.length;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        return Arrays.copyOf(payload, end);
    }

    /**
     * FATE's profile 7 samples: a single-track Matroska file whose base layer access units carry the RPU, and an
     * MPEG-TS file whose enhancement layer stream (its second video stream) carries them.
     */
    @Test
    @DisplayName("FATE's Dolby Vision profile 7 samples: the RPU, header fields and time code that ffprobe reports")
    void fateDolbyVision() throws Exception {
        for (var vector : List.of("fate-mkv-dovi-p7-hvce.mkv", "fate-mpegts-dovi-p7.ts")) {
            var video = vector.endsWith(".ts") ? 1 : 0;
            var stream = read(vector, video);
            var expected = containerRpus(stream);
            var frames = decode(stream);
            var probed = MetadataSeiCases.probe(Conformance.vector(vector), video);
            assertEquals(probed.size(), frames.size(), vector);
            for (var i = 0; i < frames.size(); i++) {
                var side = frames.get(i).sideData();
                var reported = probed.get(i);
                assertEquals(reported.containsKey("Dolby Vision RPU Data"), side.dolbyVisionRpu().isPresent(),
                        vector + ": RPU of frame " + i);
                if (side.dolbyVisionRpu().isEmpty()) {
                    continue;
                }
                var rpu = side.dolbyVisionRpu().orElseThrow();
                assertEquals(expected.get(frames.get(i).pts()), HexFormat.of().formatHex(rpu), vector + ": frame " + i);
                var parsed = DolbyVisionRpu.parse(rpu, 0, rpu.length);
                assertEquals(reported.get("Dolby Vision Metadata.rpu_format"), Integer.toString(parsed.rpuFormat()));
                assertEquals(reported.get("Dolby Vision Metadata.vdr_rpu_profile"),
                        Integer.toString(parsed.vdrRpuProfile()));
                assertEquals(reported.get("Dolby Vision Metadata.bl_bit_depth"),
                        Integer.toString(parsed.baseLayerBitDepth()));
                assertEquals(reported.get("Dolby Vision Metadata.el_bit_depth"),
                        Integer.toString(parsed.enhancementLayerBitDepth()));
                assertEquals(reported.get("Dolby Vision Metadata.vdr_bit_depth"), Integer.toString(parsed.vdrBitDepth()));
            }
            assertTrue(frames.stream().anyMatch(frame -> frame.sideData().dolbyVisionRpu().isPresent()), vector);
        }
        // the profile 7 Matroska sample also carries a time code message: 01:10:17:12 at 24000/1001 frames per second
        var frames = decode(read("fate-mkv-dovi-p7-hvce.mkv"));
        assertEquals(List.of(new Timecode(1, 10, 17, 12, 24, false)), frames.getFirst().sideData().timecodes());
        var probed = MetadataSeiCases.probeTimecodes(Conformance.vector("fate-mkv-dovi-p7-hvce.mkv"));
        assertEquals(List.of("01:10:17:12"), probed.getFirst());
    }

    /**
     * dovi_tool's profile 8.1 sample carries an RPU in each of its 259 access units. Each frame's unit must be the one
     * of its access unit in the container, and the units together the 259 dovi_tool extracts ({@code
     * dovi-tool-regular_rpu.bin}, which lists two pairs of them in another order). ffmpeg 8.0 reports no RPU on two
     * of the frames (output frames 249 and 257, which it gives the metadata of the frame before), although their
     * access units carry one, as dovi_tool and the container bytes agree; every RPU ffprobe reports must be on a frame
     * Smalt reports one for.
     */
    @Test
    @DisplayName("dovi_tool's profile 8.1 sample: every access unit's RPU, as dovi_tool extracts them")
    void doviToolSample() throws Exception {
        var stream = read("dovi-tool-regular.mkv");
        var expected = containerRpus(stream);
        var frames = decode(stream);
        assertEquals(259, frames.size());
        var decoded = new ArrayList<String>();
        for (var i = 0; i < frames.size(); i++) {
            var rpu = frames.get(i).sideData().dolbyVisionRpu().orElseThrow(AssertionError::new);
            var hex = HexFormat.of().formatHex(rpu);
            assertEquals(expected.get(frames.get(i).pts()), hex, "RPU of frame " + i);
            decoded.add(hex);
        }
        var extracted = new ArrayList<String>();
        var bin = Files.readAllBytes(Conformance.vector("dovi-tool-regular_rpu.bin"));
        for (var unit : SeiWriter.nalUnits(bin)) {
            extracted.add(HexFormat.of().formatHex(unescape(unit, 0)));
        }
        assertEquals(259, extracted.size());
        assertEquals(extracted.stream().sorted().toList(), decoded.stream().sorted().toList());
        var probed = MetadataSeiCases.probe(Conformance.vector("dovi-tool-regular.mkv"));
        assertEquals(259, probed.size());
        var reported = 0;
        for (var i = 0; i < probed.size(); i++) {
            if (probed.get(i).containsKey("Dolby Vision RPU Data")) {
                reported++;
            }
        }
        assertEquals(257, reported);
    }

    /**
     * x265 inserts the RPUs of a file in the order of its input frames, one per picture; with B pictures, each output
     * frame must carry the RPU of its input frame.
     */
    @Test
    @DisplayName("x265's --dolby-vision-rpu streams carry each input frame's RPU on its output frame")
    void x265DolbyVision() throws Exception {
        Oracle.assume("x265");
        var count = 12;
        var input = Fixtures.ffmpeg("yuv", List.of("-f", "lavfi", "-i", "testsrc2=size=64x64:rate=25"),
                List.of("-frames:v", Integer.toString(count), "-pix_fmt", "yuv420p10le", "-f", "rawvideo"));
        var rpus = new ArrayList<byte[]>();
        var file = new ByteArrayOutputStream();
        for (var i = 0; i < count; i++) {
            var rpu = DolbyVisionRpus.of(DolbyVisionRpus.Kind.PROFILE_8).frame(i).rpu();
            rpus.add(rpu);
            // x265 reads each RPU behind a start code, without the NAL unit header it writes itself
            file.writeBytes(new byte[]{0, 0, 0, 1});
            file.writeBytes(DolbyVisionRpus.escape(rpu));
        }
        var rpuFile = HevcSeiTest.write("metadata-x265.rpu", file.toByteArray());
        var output = rpuFile.resolveSibling("metadata-x265-dv.hevc");
        var result = Oracle.execute(Oracle.find("x265").orElseThrow(), Duration.ofMinutes(2), null, List.of(
                "--input", input.toString(), "--input-res", "64x64", "--fps", "25", "--input-depth", "10",
                "--output-depth", "10", "--bframes", "3", "--b-adapt", "0", "--dolby-vision-rpu", rpuFile.toString(),
                "--dolby-vision-profile", "8.1", "--vbv-bufsize", "1000", "--vbv-maxrate", "1000", "--hdr10",
                "--colorprim", "bt2020", "--transfer", "smpte2084", "--colormatrix", "bt2020nc", "--master-display",
                "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1)", "--max-cll", "1000,400",
                "--log-level", "error", "-o", output.toString()));
        assertEquals(0, result.exitCode(), "x265 failed: " + result.stderr());
        byte[] stream;
        try {
            stream = Files.readAllBytes(output);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        var frames = decode(stream);
        assertEquals(count, frames.size());
        var probed = MetadataSeiCases.probe(output);
        for (var i = 0; i < count; i++) {
            assertArrayEquals(rpus.get(i), frames.get(i).sideData().dolbyVisionRpu().orElseThrow(), "RPU of frame " + i);
            assertTrue(probed.get(i).containsKey("Dolby Vision RPU Data"), "ffprobe RPU of frame " + i);
        }
    }

    @Test
    @DisplayName("a reference processing unit that is not one, or that follows no picture, is ignored")
    void invalidRpu() throws Exception {
        var clean = stream(3, "bframes=0");
        var units = SeiWriter.nalUnits(clean);
        var out = new ByteArrayOutputStream();
        var picture = 0;
        byte[] valid = DolbyVisionRpus.of(DolbyVisionRpus.Kind.PROFILE_8).rpu();
        for (var unit : units) {
            var first = SeiWriter.firstSlice(true, unit);
            if (first && picture == 0) {
                // before the first picture of the stream: nothing to attach it to
                out.writeBytes(new byte[]{0, 0, 0, 1, 0x7C, 0x01});
                out.writeBytes(DolbyVisionRpus.escape(valid));
            }
            out.writeBytes(new byte[]{0, 0, 0, 1});
            out.writeBytes(unit);
            if (first) {
                // a unit without the prefix byte, then one of another layer, then a valid one for picture 2 only
                var rpu = picture == 0 ? Arrays.copyOfRange(valid, 1, valid.length) : valid;
                out.writeBytes(new byte[]{0, 0, 0, 1, 0x7C, (byte) (picture == 1 ? 0x09 : 0x01)});
                out.writeBytes(DolbyVisionRpus.escape(rpu));
                picture++;
            }
        }
        var frames = decode(out.toByteArray());
        assertEquals(3, frames.size());
        assertTrue(frames.get(0).sideData().dolbyVisionRpu().isEmpty());
        assertTrue(frames.get(1).sideData().dolbyVisionRpu().isEmpty());
        assertArrayEquals(valid, frames.get(2).sideData().dolbyVisionRpu().orElseThrow());
    }
}

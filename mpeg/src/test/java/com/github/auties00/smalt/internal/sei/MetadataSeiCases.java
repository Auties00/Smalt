package com.github.auties00.smalt.internal.sei;

import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.PanScan;
import com.github.auties00.smalt.video.VideoFrame;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The checks the H.264 and HEVC decoders share for the distribution metadata SEI messages: HDR10+ (SMPTE ST 2094-40),
 * active format description and bar data in registered user data (payload type 4), the pan-scan rectangle (payload
 * type 2) and the time codes of the H.264 picture timing (payload type 1) and HEVC time code (payload type 136)
 * messages. The messages are written here from their specifications, independently of Smalt's writer, and inserted
 * into encoder streams with {@link SeiWriter#insert}; the expected values come from the syntax values, and ffprobe
 * checks every entry it reports (active format, HDR10+ and time codes).
 */
public final class MetadataSeiCases {
    private MetadataSeiCases() {
    }

    /**
     * Writes an HDR10+ message: one window, or three with their geometry; a targeted system display maximum
     * luminance; optional actual peak luminance matrices (2 by 3 and 2 by 2); for each window maxscl, average maxrgb,
     * two percentiles,
     * the fraction of bright pixels, a tone mapping curve and a color saturation weight.
     */
    public static byte[] hdr10Plus(int luminance, int windows, boolean matrices) {
        var bits = new SeiWriter.Bits().u(8, 0xB5).u(16, 0x3C).u(16, 1).u(8, 4).u(8, 1).u(2, windows);
        for (var w = 1; w < windows; w++) {
            bits.u(16, 1).u(16, 2).u(16, 30).u(16, 40).u(16, 15).u(16, 20).u(8, 45).u(16, 7).u(16, 9).u(16, 5)
                    .u(1, w & 1);
        }
        bits.u(27, luminance).flag(matrices);
        if (matrices) {
            bits.u(5, 2).u(5, 3);
            for (var i = 0; i < 6; i++) {
                bits.u(4, i);
            }
        }
        for (var w = 0; w < windows; w++) {
            bits.u(17, 1000).u(17, 2000).u(17, 3000).u(17, 500).u(4, 2).u(7, 1).u(17, 100).u(7, 99).u(17, 900)
                    .u(10, 3);
        }
        bits.flag(matrices);
        if (matrices) {
            bits.u(5, 2).u(5, 2).u(4, 9).u(4, 10).u(4, 11).u(4, 12);
        }
        for (var w = 0; w < windows; w++) {
            bits.flag(true).u(12, 100).u(12, 200).u(4, 2).u(10, 300).u(10, 600).flag(w == 0).u(w == 0 ? 6 : 0, 20);
        }
        return bits.bytes();
    }

    /**
     * Returns the {@code targeted_system_display_maximum_luminance} of an HDR10+ message.
     */
    public static int targetedLuminance(byte[] message) {
        // the six header bytes, application_version, num_windows (2 bits), the geometry of each window after the
        // first (153 bits), then the 27-bit luminance
        var windows = (message[7] & 0xFF) >> 6;
        var start = 58 + (windows - 1) * 153;
        var value = 0;
        for (var bit = start; bit < start + 27; bit++) {
            value = value << 1 | (message[bit >> 3] >> (7 - (bit & 7)) & 1);
        }
        return value;
    }

    /** Writes the T.35 message of an active format description. */
    public static byte[] afd(int code) {
        return new byte[]{(byte) 0xB5, 0, 0x31, 'D', 'T', 'G', '1', 0x41, (byte) (0xF0 | code)};
    }

    /** Writes the T.35 message of ATSC bar data, a negative position meaning the bar is absent. */
    public static byte[] bars(int top, int bottom, int left, int right) {
        var bits = new SeiWriter.Bits().u(8, 0xB5).u(16, 0x31);
        for (var c : "GA94".getBytes(StandardCharsets.US_ASCII)) {
            bits.u(8, c);
        }
        bits.u(8, 6).flag(top >= 0).flag(bottom >= 0).flag(left >= 0).flag(right >= 0).u(4, 15);
        for (var position : new int[]{top, bottom, left, right}) {
            if (position >= 0) {
                bits.u(2, 3).u(14, position);
            }
        }
        return bits.bytes();
    }

    /** Writes a pan-scan rectangle payload; each rectangle is left, right, top and bottom offsets. */
    public static byte[] panScan(boolean hevc, int id, boolean persists, int[]... rectangles) {
        var bits = new SeiWriter.Bits().ue(id).flag(false).ue(rectangles.length - 1);
        for (var rectangle : rectangles) {
            for (var offset : rectangle) {
                bits.se(offset);
            }
        }
        if (hevc) {
            bits.flag(persists);
        } else {
            bits.ue(persists ? 1 : 0);
        }
        return bits.bytes();
    }

    /** Writes a pan-scan rectangle payload that cancels the previous message. */
    public static byte[] panScanCancel(int id) {
        return new SeiWriter.Bits().ue(id).flag(true).bytes();
    }

    /**
     * A clock timestamp: the {@code counting_type}, {@code cnt_dropped_flag}, {@code n_frames} and time; a negative
     * seconds, minutes or hours value leaves that value and the ones after it out of a timestamp without
     * {@code full_timestamp_flag}.
     */
    public record Clock(int countingType, boolean dropped, int frames, int seconds, int minutes, int hours,
                        boolean full) {
        /** A full timestamp. */
        public static Clock full(int countingType, boolean dropped, int frames, int seconds, int minutes, int hours) {
            return new Clock(countingType, dropped, frames, seconds, minutes, hours, true);
        }

        private void time(SeiWriter.Bits bits) {
            if (full) {
                bits.u(6, seconds).u(6, minutes).u(5, hours);
                return;
            }
            bits.flag(seconds >= 0);
            if (seconds >= 0) {
                bits.u(6, seconds).flag(minutes >= 0);
                if (minutes >= 0) {
                    bits.u(6, minutes).flag(hours >= 0);
                    if (hours >= 0) {
                        bits.u(5, hours);
                    }
                }
            }
        }
    }

    /** Writes an HEVC time code payload (H.265 D.2.27), with a time offset of 7 bits. */
    public static byte[] timeCode(Clock... clocks) {
        var bits = new SeiWriter.Bits().u(2, clocks.length);
        for (var clock : clocks) {
            bits.flag(true).flag(false).u(5, clock.countingType).flag(clock.full).flag(false).flag(clock.dropped)
                    .u(9, clock.frames);
            clock.time(bits);
            bits.u(5, 7).u(7, 3);
        }
        return bits.bytes();
    }

    /**
     * Writes an H.264 picture timing payload for a sequence without HRD parameters ({@code time_offset_length} 24):
     * the {@code pic_struct}, then one clock timestamp for each that Table D-1 gives it, each with
     * {@code nuit_field_based_flag} 1.
     */
    public static byte[] pictureTiming(int picStruct, Clock... clocks) {
        var bits = new SeiWriter.Bits().u(4, picStruct);
        for (var clock : clocks) {
            bits.flag(true).u(2, 0).flag(true).u(5, clock.countingType).flag(clock.full).flag(false)
                    .flag(clock.dropped).u(8, clock.frames);
            clock.time(bits);
            bits.u(24, 5);
        }
        return bits.bytes();
    }

    private static Object[] message(int type, byte[] payload) {
        return new Object[]{type, payload};
    }

    /**
     * Checks the entries of a 6-picture stream without reordering whose first picture is its only IDR picture: the
     * HDR10+ message, active format and bar data apply to their picture only, the pan-scan rectangle follows its
     * persistence and cancel flag, and messages whose syntax is invalid are ignored.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream
     * @param decode decodes a stream into its frames
     */
    public static void perPicture(boolean hevc, byte[] clean, Throwing.Function<byte[], List<VideoFrame>> decode)
            throws Exception {
        var oneWindow = hdr10Plus(400, 1, false);
        var threeWindows = hdr10Plus(1000, 3, true);
        var badVersion = oneWindow.clone();
        badVersion[6] = 2;
        var truncated = java.util.Arrays.copyOf(threeWindows, threeWindows.length - 6);
        byte[] afdWithoutFormat = {(byte) 0xB5, 0, 0x31, 'D', 'T', 'G', '1', 0x01};
        var messages = new HashMap<Integer, List<Object[]>>();
        messages.put(0, List.<Object[]>of(message(4, oneWindow), message(4, afd(9)), message(4, bars(59, 420, -1, -1)),
                message(2, panScan(hevc, 1, true, new int[]{16, -32, 48, -64}, new int[]{-8, 0, 4, 1}))));
        messages.put(1, List.<Object[]>of(message(4, badVersion), message(4, afdWithoutFormat)));
        messages.put(2, List.<Object[]>of(message(4, threeWindows), message(4, afd(10)),
                message(4, bars(-1, -1, 100, 540))));
        messages.put(3, List.<Object[]>of(message(2, panScanCancel(1)), message(4, truncated)));
        messages.put(4, List.<Object[]>of(message(2, panScan(hevc, 2, false, new int[]{1, 2, 3, 4})),
                message(4, bars(16383, -1, -1, -1))));
        var stream = SeiWriter.insert(clean, hevc, true, picture -> messages.containsKey(picture)
                ? List.of(SeiWriter.nal(hevc, messages.get(picture))) : List.of());
        var frames = decode.apply(stream).stream().map(VideoFrame::sideData).toList();
        assertEquals(6, frames.size());
        var twoRectangles = new PanScan(List.of(new PanScan.Rectangle(16, -32, 48, -64),
                new PanScan.Rectangle(-8, 0, 4, 1)));
        byte[][] hdr = {oneWindow, null, threeWindows, null, null, null};
        int[] formats = {9, -1, 10, -1, -1, -1};
        BarData[] bars = {BarData.letterbox(59, 420), null, BarData.pillarbox(100, 540), null,
                new BarData(OptionalInt.of(16383), OptionalInt.empty(), OptionalInt.empty(), OptionalInt.empty()), null};
        PanScan[] panScans = {twoRectangles, twoRectangles, twoRectangles, null,
                PanScan.of(new PanScan.Rectangle(1, 2, 3, 4)), null};
        for (var i = 0; i < frames.size(); i++) {
            var frame = frames.get(i);
            assertArrayEquals(hdr[i], frame.hdr10Plus().orElse(null), "HDR10+ of frame " + i);
            assertEquals(formats[i] < 0 ? OptionalInt.empty() : OptionalInt.of(formats[i]), frame.activeFormat(),
                    "active format of frame " + i);
            assertEquals(Optional.ofNullable(bars[i]), frame.barData(), "bar data of frame " + i);
            assertEquals(Optional.ofNullable(panScans[i]), frame.panScan(), "pan-scan of frame " + i);
            assertTrue(frame.timecodes().isEmpty(), "time codes of frame " + i);
            assertTrue(frame.dolbyVisionRpu().isEmpty(), "Dolby Vision unit of frame " + i);
        }
    }

    /**
     * Checks that the active format and the HDR10+ message of each picture follow it into output order on a stream
     * with B frames: picture {@code i} in decoding order carries active format {@code i % 16} and an HDR10+ message
     * whose targeted luminance is {@code 100 + i}. The active formats of the output frames must be those ffprobe
     * reports, and for HEVC, which ffmpeg reads HDR10+ from, the luminances too.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream, with reordering
     * @param scratch writes a stream to a scratch file for ffprobe
     * @param decode decodes a stream into its frames
     */
    public static void outputOrderMatchesFfprobe(boolean hevc, byte[] clean, Throwing.Function<byte[], Path> scratch,
                                                 Throwing.Function<byte[], List<VideoFrame>> decode) throws Exception {
        var stream = SeiWriter.insert(clean, hevc, true, picture -> List.of(SeiWriter.nal(hevc, List.<Object[]>of(
                message(4, afd(picture % 16)), message(4, hdr10Plus(100 + picture, 1, false))))));
        var probed = probe(scratch.apply(stream));
        var frames = decode.apply(stream);
        assertEquals(probed.size(), frames.size());
        var reordered = false;
        for (var i = 0; i < frames.size(); i++) {
            var side = frames.get(i).sideData();
            var reported = probed.get(i);
            var format = side.activeFormat().orElseThrow();
            assertEquals(Integer.parseInt(reported.get("Active format description.active_format")), format,
                    "active format of frame " + i);
            var luminance = targetedLuminance(side.hdr10Plus().orElseThrow());
            assertEquals(format, (luminance - 100) % 16, "HDR10+ and active format of frame " + i);
            if (hevc) {
                assertEquals(luminance + "/1", reported.get("HDR Dynamic Metadata SMPTE2094-40 (HDR10+)"
                        + ".targeted_system_display_maximum_luminance"), "HDR10+ of frame " + i);
            }
            reordered |= luminance - 100 != i;
        }
        assertTrue(reordered, "the stream reorders its pictures");
    }

    /**
     * Checks the time codes of a 6-picture stream without reordering at 30000/1001 frames per second against
     * ffprobe and the specification.
     *
     * <p>Drop-frame counting is {@code counting_type} 4 (H.264 Table D-2, H.265 Table D.2), whatever
     * {@code cnt_dropped_flag} says: that flag only tells that frame numbers were skipped just before. ffmpeg 8.0
     * reads the flag as the drop-frame indicator instead (its HEVC decoder alone, its H.264 decoder together with
     * {@code counting_type} 4), so pictures 1 and 2, where the two readings differ, are compared with the
     * specification only. ffmpeg's H.264 decoder also keeps the drop flags of the picture before for the later
     * timestamps of a picture, and gives a timestamp without minutes and hours zero minutes and hours instead of
     * those of the previous timestamp (H.264 D.2.3 infers them from it, as H.265 D.3.27 does and ffmpeg's HEVC
     * decoder follows): for H.264 only the seconds and frames of picture 4, and the digits of the first time code of
     * picture 5, are compared with ffprobe.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream, whose sequence parameter set signals {@code pic_struct} (H.264) and no HRD parameters
     * @param scratch writes a stream to a scratch file for ffprobe
     * @param decode decodes a stream into its frames
     */
    public static void timecodesMatchFfprobe(boolean hevc, byte[] clean, Throwing.Function<byte[], Path> scratch,
                                             Throwing.Function<byte[], List<VideoFrame>> decode) throws Exception {
        List<List<Clock>> clocks = List.of(
                List.of(Clock.full(0, false, 5, 7, 8, 9)),
                List.of(Clock.full(4, false, 6, 7, 8, 9)),
                List.of(Clock.full(0, true, 7, 7, 8, 9)),
                List.of(Clock.full(4, true, 2, 0, 1, 10)),
                // seconds only: the minutes and hours of the previous timestamp
                List.of(new Clock(1, false, 29, 59, -1, -1, false)),
                List.of(Clock.full(0, false, 3, 0, 0, 0), new Clock(0, false, 4, -1, -1, -1, false)));
        var stream = SeiWriter.insert(clean, hevc, true, picture -> {
            var list = clocks.get(picture);
            var array = list.toArray(Clock[]::new);
            return List.of(hevc ? SeiWriter.nal(true, 136, timeCode(array))
                    : SeiWriter.nal(false, 1, pictureTiming(list.size() == 1 ? 0 : 3, array)));
        });
        var expected = List.of(
                List.of(new Timecode(9, 8, 7, 5, 30, false)),
                List.of(new Timecode(9, 8, 7, 6, 30, true)),
                List.of(new Timecode(9, 8, 7, 7, 30, false)),
                List.of(new Timecode(10, 1, 0, 2, 30, true)),
                List.of(new Timecode(10, 1, 59, 29, 30, false)),
                List.of(new Timecode(0, 0, 0, 3, 30, false), new Timecode(0, 0, 0, 4, 30, false)));
        var frames = decode.apply(stream);
        assertEquals(expected.size(), frames.size());
        for (var i = 0; i < frames.size(); i++) {
            assertEquals(expected.get(i), frames.get(i).sideData().timecodes(), "time codes of frame " + i);
        }
        var probed = probeTimecodes(scratch.apply(stream));
        assertEquals(expected.size(), probed.size());
        for (var i = 0; i < probed.size(); i++) {
            var text = expected.get(i).stream().map(Timecode::toString).toList();
            if (i == 1 || i == 2) {
                continue;
            }
            if (!hevc && i == 4) {
                assertEquals(1, probed.get(i).size(), "time code count of frame " + i);
                assertEquals(text.getFirst().substring(6, 8) + text.getFirst().substring(9),
                        probed.get(i).getFirst().substring(6, 8) + probed.get(i).getFirst().substring(9),
                        "seconds and frames of frame " + i);
                continue;
            }
            if (!hevc && i == 5) {
                assertEquals(text.size(), probed.get(i).size(), "time code count of frame " + i);
                assertEquals(text.getFirst().replace(':', ';'), probed.get(i).getFirst().replace(':', ';'),
                        "first time code of frame " + i);
                continue;
            }
            assertEquals(text, probed.get(i), "time codes of frame " + i);
        }
    }

    /**
     * Inserts random payloads of the metadata message types into a stream, many behind a valid HDR10+, active format
     * or bar data header, and checks the decoder neither throws nor loses a frame.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream
     * @param decode decodes a stream into its frames
     */
    public static void randomPayloads(boolean hevc, byte[] clean, Throwing.Function<byte[], List<VideoFrame>> decode)
            throws Exception {
        var expected = decode.apply(clean).size();
        byte[][] prefixes = {{(byte) 0xB5, 0, 0x3C, 0, 1, 4, 1}, {(byte) 0xB5, 0, 0x31, 'D', 'T', 'G', '1'},
                {(byte) 0xB5, 0, 0x31, 'G', 'A', '9', '4', 6}, {}};
        var random = new Random(hevc ? 2094 : 2016);
        for (var round = 0; round < 40; round++) {
            var stream = SeiWriter.insert(clean, hevc, false, picture -> {
                var messages = new ArrayList<Object[]>();
                for (var prefix : prefixes) {
                    var payload = java.util.Arrays.copyOf(prefix, prefix.length + random.nextInt(60));
                    for (var i = prefix.length; i < payload.length; i++) {
                        payload[i] = (byte) random.nextInt(256);
                    }
                    messages.add(message(4, payload));
                }
                for (var type : hevc ? new int[]{2, 136} : new int[]{2}) {
                    var payload = new byte[1 + random.nextInt(30)];
                    random.nextBytes(payload);
                    messages.add(message(type, payload));
                }
                return List.of(SeiWriter.nal(hevc, messages));
            });
            var frames = decode.apply(stream);
            assertEquals(expected, frames.size(), "round " + round);
            assertFalse(frames.stream().anyMatch(frame -> frame.picture() == null));
        }
    }

    /**
     * Returns, for each frame ffprobe outputs, its side data entries as {@code "<side data type>.<key>"} to the
     * value.
     */
    public static List<Map<String, String>> probe(Path file) throws IOException {
        return probe(file, 0);
    }

    /**
     * Returns, for each frame ffprobe outputs of a video stream, its side data entries as
     * {@code "<side data type>.<key>"} to the value.
     *
     * @param file the file
     * @param video the index of the stream among the file's video streams
     * @return the entries of each frame
     */
    public static List<Map<String, String>> probe(Path file, int video) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "v:" + video, "-show_frames", "-show_entries", "frame=pkt_pos:frame_side_data",
                "-of", "flat", file.toString())), StandardCharsets.UTF_8);
        var values = new HashMap<String, String>();
        for (var line : output.lines().toList()) {
            var equals = line.indexOf('=');
            if (equals > 0) {
                values.put(line.substring(0, equals), line.substring(equals + 1).replace("\"", ""));
            }
        }
        var frames = new ArrayList<Map<String, String>>();
        for (var frame = 0; values.containsKey("frames.frame." + frame + ".pkt_pos"); frame++) {
            var entries = new HashMap<String, String>();
            for (var side = 0; ; side++) {
                var prefix = "frames.frame." + frame + ".side_data_list.side_data." + side + ".";
                var type = values.get(prefix + "side_data_type");
                if (type == null) {
                    break;
                }
                entries.put(type, "");
                for (var entry : values.entrySet()) {
                    if (entry.getKey().startsWith(prefix)) {
                        entries.put(type + "." + entry.getKey().substring(prefix.length()), entry.getValue());
                    }
                }
            }
            frames.add(entries);
        }
        return frames;
    }

    /** Returns the SMPTE 12-1 time codes ffprobe reports for each frame, as text. */
    public static List<List<String>> probeTimecodes(Path file) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "v:0", "-show_frames", "-show_entries", "frame=pkt_pos:frame_side_data",
                file.toString())), StandardCharsets.UTF_8);
        var frames = new ArrayList<List<String>>();
        List<String> current = null;
        var inTimecode = false;
        for (var line : output.lines().toList()) {
            if (line.equals("[FRAME]")) {
                current = new ArrayList<>();
                frames.add(current);
            } else if (line.equals("side_data_type=SMPTE 12-1 timecode")) {
                inTimecode = true;
            } else if (line.equals("[/SIDE_DATA]")) {
                inTimecode = false;
            } else if (inTimecode && current != null && line.startsWith("value=")) {
                current.add(line.substring("value=".length()));
            }
        }
        return frames;
    }
}

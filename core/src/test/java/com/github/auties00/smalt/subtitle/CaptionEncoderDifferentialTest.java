package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Tolerance;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the closed captions {@link CaptionEncoder} writes with ffmpeg's {@code cc_dec} (black box): the
 * {@code cc_data} of each frame is carried in the ATSC caption SEI messages of a libx264 video, which ffmpeg reads
 * through the {@code subcc} output of its {@code movie} source, and in a QuickTime {@code c608} track written by
 * {@link Mp4Muxer}, which ffmpeg decodes directly. ffmpeg must read the text of every cue, in order, with the times
 * of the cues.
 *
 * <p>Tolerance ({@link Tolerance#maxAbs(double)} of 34 ms, one frame): as in {@link ClosedCaptionDifferentialTest},
 * Smalt's cues must carry the same text as ffmpeg's without markup, end within one frame of them and start no earlier
 * than one frame before them; ffmpeg's pop-on cues must start and end within one frame of the cues encoded, and its
 * roll-up and paint-on cues carry the text encoded (ffmpeg starts such a cue when the caption before it ends).
 */
@DisplayName("closed caption encoding against ffmpeg")
class CaptionEncoderDifferentialTest {
    private static final Rational RATE = new Rational(30000, 1001);
    private static final Tolerance FRAME = Tolerance.maxAbs(34);

    static List<SubtitleCue> cues() {
        return List.of(SubtitleCue.of(1_000_000, 2_500_000, "Hello from Smalt"),
                SubtitleCue.of(2_500_000, 4_000_000, "<i>Two rows</i>\nof caption text"),
                SubtitleCue.of(5_000_000, 7_000_000, "<font color=\"#ffff00\">Yellow</font> ♪ café"),
                SubtitleCue.of(7_500_000, 9_500_000, "Last one, with a line long enough to be wrapped"));
    }

    static List<Packet> encode(Codec codec, CaptionEncoder.Style style) {
        var track = CaptionEncoder.track(codec, 2, RATE);
        var encoder = CaptionEncoder.builder(track, RATE).style(style).build();
        var packets = new ArrayList<Packet>();
        for (var cue : cues()) {
            packets.addAll(encoder.encode(cue, SubtitleMarkup.SUBRIP));
        }
        packets.addAll(encoder.flush());
        return packets;
    }

    /**
     * Returns ten seconds of 29.97 Hz libx264 video, with the constructs of each frame in a caption SEI message.
     */
    static Path video(List<Packet> captions, String name) throws IOException, MediaException, MediaException.Malformed,
            InterruptedException {
        var raw = ClosedCaptionDifferentialTest.directory().resolve("encoder-raw.mkv");
        Oracle.assumeEncoder("libx264");
        if (!Files.exists(raw)) {
            Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-hide_banner", "-loglevel", "error",
                    "-y", "-f", "lavfi", "-i", "testsrc=s=96x64:r=30000/1001:d=11", "-c:v", "libx264", "-preset",
                    "ultrafast", "-bf", "2", "-pix_fmt", "yuv420p", raw.toString()));
        }
        var output = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(raw)); var muxer = new MatroskaMuxer(output)) {
            var video = demuxer.tracks().getFirst();
            muxer.addTrack(video);
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var index = (int) Math.round(video.timeBase().toMicros(packet.pts()) * 30_000.0 / 1001 / 1_000_000);
                var data = index >= 0 && index < captions.size()
                        ? CaptionScript.withSei(packet.data(), captions.get(index).data(), Codec.H264)
                        : packet.data();
                muxer.writePacket(packet.withData(data));
            }
            muxer.finish();
        }
        var file = ClosedCaptionDifferentialTest.directory().resolve(name);
        Files.write(file, output.toByteArray());
        return file;
    }

    static void assertEncoded(List<ClosedCaptionDifferentialTest.Cue> actual, CaptionEncoder.Style style) {
        var expected = cues();
        var texts = List.of("Hello from Smalt", "Two rows\nof caption text", "Yellow ♪ café",
                "Last one, with a line long\nenough to be wrapped");
        var lines = style == CaptionEncoder.Style.ROLL_UP ? texts.stream().flatMap(String::lines).toList() : texts;
        // a roll-up caption shows the rows before it above its own: its last row is the one it adds
        var shown = rows(actual).stream().map(cue -> style == CaptionEncoder.Style.ROLL_UP
                ? cue.text().lines().reduce((first, second) -> second).orElseThrow() : cue.text()).toList();
        assertEquals(lines, shown, actual.toString());
        if (style != CaptionEncoder.Style.POP_ON) {
            return;
        }
        // rows centered in the 32 columns: ffmpeg indents each row by its column past the leftmost row's, with
        // no-break spaces; "Two rows" is 9 columns with the mid-row code of its italics (column 11) and "of caption
        // text" 15 (column 8); the wrapped rows of the last cue are 26 (column 3) and 20 (column 6) wide
        var indents = actual.stream().map(cue -> cue.text().replace("\r", "").lines()
                .map(row -> (int) row.chars().takeWhile(character -> character == ' ').count()).toList())
                .toList();
        assertEquals(List.of(List.of(0), List.of(4, 0), List.of(0), List.of(0, 3)), indents, actual.toString());
        FRAME.assertWithin("cue starts", expected.stream().mapToInt(cue -> (int) (cue.startMicros() / 1000))
                .toArray(), actual.stream().mapToInt(cue -> (int) cue.start()).toArray());
        FRAME.assertWithin("cue ends", expected.stream().mapToInt(cue -> (int) (cue.endMicros() / 1000))
                .toArray(), actual.stream().mapToInt(cue -> (int) cue.end()).toArray());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(CaptionEncoder.Style.class)
    @DisplayName("ffmpeg reads the CEA-608 captions carried in H.264 caption SEI messages")
    void sei(CaptionEncoder.Style style) throws IOException, MediaException, InterruptedException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var packets = encode(Codec.CEA_708, style);
        var file = video(packets, "encoder-" + style + ".mkv");
        var expected = ClosedCaptionDifferentialTest.ffmpeg(file);
        assertEncoded(expected, style);
        ClosedCaptionDifferentialTest.assertSameCaptions(rows(expected),
                rows(ClosedCaptionDifferentialTest.smalt(file)));
    }

    /**
     * Returns cues with each row of their text stripped of the spaces that place it, which ffmpeg keeps as
     * no-break spaces.
     */
    static List<ClosedCaptionDifferentialTest.Cue> rows(List<ClosedCaptionDifferentialTest.Cue> cues) {
        return cues.stream().map(cue -> new ClosedCaptionDifferentialTest.Cue(cue.start(), cue.end(),
                String.join("\n", cue.text().replace(' ', ' ').strip().lines().map(String::strip)
                        .toList()))).toList();
    }

    @Test
    @DisplayName("ffmpeg reads the CEA-608 captions of a QuickTime c608 track")
    void quickTime() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var packets = encode(Codec.CEA_608, CaptionEncoder.Style.POP_ON);
        var output = MediaSink.memory();
        try (var muxer = new Mp4Muxer(output)) {
            muxer.addTrack(CaptionEncoder.track(Codec.CEA_608, 2, RATE));
            for (var packet : packets) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        var file = ClosedCaptionDifferentialTest.directory().resolve("encoder-c608.mov");
        Files.write(file, output.toByteArray());
        var srt = new String(Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-i",
                file.toString(), "-map", "0:0", "-f", "srt", "-")), StandardCharsets.UTF_8);
        var actual = new ArrayList<ClosedCaptionDifferentialTest.Cue>();
        for (var block : srt.replace("\r", "").split("\n\n")) {
            var lines = block.strip().split("\n", 3);
            if (lines.length < 3) {
                continue;
            }
            var matcher = java.util.regex.Pattern.compile(
                    "(\\d+):(\\d+):(\\d+),(\\d+) --> (\\d+):(\\d+):(\\d+),(\\d+)").matcher(lines[1]);
            assertTrue(matcher.matches(), lines[1]);
            actual.add(new ClosedCaptionDifferentialTest.Cue(ClosedCaptionDifferentialTest.millis(matcher, 1),
                    ClosedCaptionDifferentialTest.millis(matcher, 5),
                    Subtitles.plainText(lines[2], SubtitleMarkup.SUBRIP)));
        }
        assertEncoded(actual, CaptionEncoder.Style.POP_ON);
    }
}

package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Files ffmpeg wrote with extreme times: every demuxer finds the times ffprobe finds. */
@Tag("harness")
@Tag("harness-extremes")
@DisplayName("Extreme values: demuxers")
class DemuxExtremesTest {
    /**
     * One file.
     *
     * @param container its format
     * @param kind the kind of its track
     * @param recipe makes it
     */
    private record Input(ContainerFormat container, TrackKind kind, Recipe recipe) {
    }

    private static List<Case<Input>> inputs() {
        var cases = new ArrayList<Case<Input>>();
        for (var container : List.of("mp4", "fragmented-mp4", "matroska", "webm", "mpegts", "ogg")) {
            var format = switch (container) {
                case "mp4", "fragmented-mp4" -> ContainerFormat.MP4;
                case "mpegts" -> ContainerFormat.MPEG_TS;
                case "ogg" -> ContainerFormat.OGG;
                default -> ContainerFormat.MATROSKA;
            };
            for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                if (container.equals("ogg") && kind == TrackKind.VIDEO) {
                    continue;
                }
                for (var timing : Timing.all()) {
                    if (timing.place() != Timing.MIDDLE) {
                        // the filter that sets the times does not know which packet is the last
                        continue;
                    }
                    if (format == ContainerFormat.MPEG_TS && !timing.storable(format, new Rational(1, 90_000), 0,
                            false)) {
                        // a jump past half of the clock is as well one back
                        continue;
                    }
                    if (timing.start() < 0 && (format == ContainerFormat.MATROSKA || format == ContainerFormat.OGG)) {
                        // these have no time before zero: ffmpeg writes a file that says something else
                        continue;
                    }
                    if (timing.longest() >= Integer.MAX_VALUE && format == ContainerFormat.MP4
                            && kind == TrackKind.VIDEO) {
                        // ffmpeg's muxer refuses a distance that takes more than 31 bits
                        continue;
                    }
                    cases.add(new Case<>(container + "/" + kind.name().toLowerCase(Locale.ROOT), timing.name(),
                            new Input(format, kind, recipe(container, kind, timing))));
                }
            }
        }
        return cases;
    }

    private static Recipe recipe(String container, TrackKind kind, Timing timing) {
        var video = kind == TrackKind.VIDEO;
        var webm = container.equals("webm");
        var arguments = new ArrayList<String>(List.of("-f", "lavfi", "-i", video ? "testsrc2=size=64x64:rate=30"
                : "sine=r=48000", video ? "-frames:v" : "-frames:a", "12"));
        arguments.addAll(video ? List.of("-c:v", webm ? "libvpx-vp9" : "libx264", "-pix_fmt", "yuv420p")
                : List.of("-c:a", webm || container.equals("ogg") ? "libopus" : "aac"));
        if (video && container.equals("mpegts")) {
            // the filter moves each packet by its own time, and here both times have to jump at the same one
            arguments.addAll(List.of("-bf", "0"));
        }
        if (video) {
            // the filter counts in the ticks of the encoder; those of a sound are its samples
            arguments.addAll(List.of("-enc_time_base", "1:90000"));
        }
        var shift = "+" + timing.start() + (timing.longest() == 0 ? "" : "+gt(%s-STARTPTS\\," + "%s)*"
                + timing.longest());
        var middle = video ? "16200" : "4320";
        arguments.addAll(List.of(video ? "-bsf:v" : "-bsf:a", "setts=pts=PTS" + shift.formatted("PTS", middle)
                + ":dts=DTS" + shift.formatted("DTS", middle)));
        switch (container) {
            case "mp4" -> arguments.addAll(List.of("-video_track_timescale", "90000"));
            case "fragmented-mp4" -> arguments.addAll(List.of("-video_track_timescale", "90000", "-movflags",
                    "empty_moov+default_base_moof", "-frag_duration", "200000"));
            // the times as given: ffmpeg otherwise puts 1.4 s before them
            case "mpegts" -> arguments.addAll(List.of("-muxdelay", "0", "-muxpreload", "0"));
            default -> {
            }
        }
        // as they are: ffmpeg otherwise moves a file with negative times
        arguments.addAll(List.of("-avoid_negative_ts", "disabled", "-max_interleave_delta", "0"));
        var extension = switch (container) {
            case "mp4", "fragmented-mp4" -> "mp4";
            case "matroska" -> "mkv";
            case "mpegts" -> "ts";
            default -> container;
        };
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    @TestFactory
    @DisplayName("a time in a file is read as ffprobe reads it")
    Stream<DynamicTest> demux() throws Exception {
        return Check.of(DemuxExtremesTest.class).cases("demux", inputs(), DemuxExtremesTest::demux);
    }

    private static void demux(Input input, CaseRun run) throws Exception {
        Path file;
        try {
            file = Corpus.file(input.recipe());
        } catch (IllegalStateException refused) {
            throw Skip.now("input:no-file", "ffmpeg does not write this time: " + refused.getMessage().lines()
                    .reduce((first, last) -> last).orElse(""));
        }
        Judges.agree(run, input.container(), input.kind(), file);
    }
}

package com.github.auties00.smalt.harness.ways;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoReader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;

/** The pictures of a video as ffmpeg decodes and times them. */
public final class PlainVideo {
    /** The unit of the times in Matroska, and of what ffmpeg makes of a frame rate that is no whole number of them. */
    private static final double MATROSKA = 1000;

    private record Shown(double micros, String hash) {
    }

    private PlainVideo() {
        throw new AssertionError();
    }

    /** States that Smalt shows the pictures ffmpeg shows, at the same distances. */
    public static void judge(CaseRun run, Path file) throws Exception {
        var ours = new ArrayList<Shown>();
        String format;
        try (var reader = VideoReader.open(MediaSource.of(file))) {
            var base = reader.track().timeBase();
            format = reader.format().name();
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                ours.add(new Shown(1e6 * frame.pts() * base.numerator() / base.denominator(), hash((YuvPicture)
                        frame.picture())));
            }
        }
        // without the threshold ffmpeg closes a jump of more than 30 hours
        var lines = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-dts_error_threshold",
                "1e13", "-i", file.toString(), "-map", "0:v:0",
                "-fps_mode", "passthrough", "-enc_time_base", "demux", "-pix_fmt",
                "yuv420p", "-f", "framemd5", "-"), StandardCharsets.UTF_8).lines().toList();
        var unit = lines.stream().filter(line -> line.startsWith("#tb 0:")).findFirst().orElseThrow().substring(6)
                .strip().split("/");
        var theirs = lines.stream().filter(line -> !line.startsWith("#")).map(line -> line.split(","))
                .map(fields -> new Shown(1e6 * Long.parseLong(fields[2].strip()) * Long.parseLong(unit[0])
                        / Long.parseLong(unit[1]), fields[5].strip())).toList();
        run.expect("plain.count", ours.size() == theirs.size() && !ours.isEmpty(), ours.size() + " pictures, ffmpeg "
                + theirs.size());
        // a time of an MP4 file or a transport stream is a whole number of ticks for both
        var tolerance = format.equals("MATROSKA") ? MATROSKA : 1;
        for (var index = 0; index < Math.min(ours.size(), theirs.size()); index++) {
            var at = ours.get(index).micros() - ours.getFirst().micros();
            var expected = theirs.get(index).micros() - theirs.getFirst().micros();
            if (!ours.get(index).hash().equals(theirs.get(index).hash()) || Math.abs(at - expected) > tolerance) {
                run.expect("plain.pictures", false, "picture " + index + " is " + (ours.get(index).hash().equals(theirs
                        .get(index).hash()) ? "the same" : "another") + ", " + at + " us after the first, ffmpeg "
                        + expected + others(ours, theirs, index) + full(ours, theirs, tolerance, file));
                return;
            }
        }
        // stated where it holds too, so that a table can say that the pictures were compared
        run.expect("plain.pictures", true, "");
    }

    /**
     * Says that every picture whose time differs from ffmpeg's is one that the file states 2^31 - 1 ticks after its decode
     * time, the most that a composition offset holds: then the file is wrong and not the reader. Where ffmpeg gives two
     * pictures one time after such a packet its times are no measure, and those of the packets are.
     */
    private static String full(List<Shown> ours, List<Shown> theirs, double tolerance, Path file) throws Exception {
        var full = new ArrayList<Double>();
        var times = new ArrayList<Double>();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().stream().filter(VideoTrack.class::isInstance).findFirst().orElseThrow();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    var time = 1e6 * packet.pts() * track.timeBase().numerator() / track.timeBase().denominator();
                    times.add(time);
                    if (packet.pts() - packet.dts() == Integer.MAX_VALUE) {
                        full.add(time);
                    }
                }
            }
        }
        var others = IntStream.range(0, Math.min(ours.size(), theirs.size())).filter(index -> Math.abs(ours.get(index)
                .micros() - ours.getFirst().micros() - theirs.get(index).micros() + theirs.getFirst().micros()) > tolerance)
                .mapToObj(index -> ours.get(index).micros()).toList();
        var twice = theirs.stream().map(Shown::micros).distinct().count() < theirs.size();
        return !others.isEmpty() && full.containsAll(others) || twice && !full.isEmpty() && times.stream().sorted().toList()
                .equals(ours.stream().map(Shown::micros).sorted().toList()) ? ", all of them with a full offset" : "";
    }

    /** Says which pictures after one are others than ffmpeg shows or come after another pause, as the first must not hide them. */
    private static String others(List<Shown> ours, List<Shown> theirs, int from) {
        var end = Math.min(ours.size(), theirs.size());
        var others = IntStream.range(from + 1, end).filter(index -> !ours.get(index).hash().equals(theirs.get(index).hash()))
                .boxed().toList();
        var pauses = IntStream.range(from + 1, end).filter(index -> Math.abs(ours.get(index).micros() - ours.get(index - 1)
                .micros() - theirs.get(index).micros() + theirs.get(index - 1).micros()) > 2 * MATROSKA).boxed().toList();
        return (others.isEmpty() ? "" : ", later pictures are others too: " + others) + (pauses.isEmpty() ? ""
                : ", later pauses too: " + pauses);
    }

    /** Returns the MD5 of the samples as ffmpeg lays them out: the planes one after the other, without padding. */
    private static String hash(YuvPicture picture) throws Exception {
        var digest = MessageDigest.getInstance("MD5");
        for (var row = 0; row < picture.height(); row++) {
            digest.update(picture.y(), row * picture.yStride(), picture.width());
        }
        for (var plane : new byte[][]{picture.u(), picture.v()}) {
            for (var row = 0; row < picture.chromaHeight(); row++) {
                digest.update(plane, row * picture.uvStride(), picture.chromaWidth());
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}

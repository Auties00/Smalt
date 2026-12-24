package com.github.auties00.smalt.harness.ways;

import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.video.VideoReader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;

/** The first pictures of a file as ffmpeg decodes and times them. */
final class PlainPictures {
    /** The unit of the times in Matroska, and of what ffmpeg makes of a frame rate that is no whole number of them. */
    private static final double MATROSKA = 1000;

    private record Shown(double micros, String hash) {
    }

    private PlainPictures() {
        throw new AssertionError();
    }

    /** States that Smalt shows the pictures ffmpeg shows, at the same distances. */
    static void judge(CaseRun run, Path file, int count) throws Exception {
        var ours = new ArrayList<Shown>();
        String format;
        try (var reader = VideoReader.open(MediaSource.of(file))) {
            var base = reader.track().timeBase();
            format = reader.format().name();
            while (ours.size() < count) {
                var frame = reader.read();
                if (frame == null) {
                    break;
                }
                ours.add(new Shown(1e6 * frame.pts() * base.numerator() / base.denominator(), hash((YuvPicture)
                        frame.picture())));
            }
        }
        var lines = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:v:0",
                "-frames:v", Integer.toString(count), "-fps_mode", "passthrough", "-enc_time_base", "demux", "-pix_fmt",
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
                        + expected);
                return;
            }
        }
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

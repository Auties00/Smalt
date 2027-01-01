package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What ffmpeg says about a file it wrote and coded itself, in the format under test: a warning it gives there too is a
 * habit of the tool and not a fault of Smalt's file. Nothing of Smalt is in a control.
 */
final class Control {
    private static final Map<String, List<String>> WARNINGS = new ConcurrentHashMap<>();

    private Control() {
        throw new AssertionError();
    }

    /**
     * Returns the warnings of ffprobe and ffmpeg about ffmpeg's own file.
     *
     * @param container the container
     * @param codec the codec
     * @param layout ffmpeg's name of the channel layout, or {@code null} for pictures
     * @return the warnings, none where ffmpeg does not write the combination
     */
    static List<String> warnings(OutputContainer container, Codec codec, String layout) throws Exception {
        var key = container + "-" + codec + "-" + layout;
        var known = WARNINGS.get(key);
        if (known == null) {
            known = new ArrayList<>(make(container, codec, layout, key));
            if (layout != null && !layout.equals("stereo") && !layout.equals("mono")) {
                // ffmpeg does not code every layout, and says most things of two channels too
                known.addAll(warnings(container, codec, "stereo"));
            }
            WARNINGS.put(key, known);
        }
        return known;
    }

    private static List<String> make(OutputContainer container, Codec codec, String layout, String key)
            throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-f", "lavfi", "-i"));
        if (layout == null) {
            var encoder = switch (codec) {
                case H264 -> "libx264";
                case HEVC -> "libx265";
                case VP8 -> "libvpx";
                case VP9 -> "libvpx-vp9";
                case AV1 -> "libsvtav1";
                case MPEG1_VIDEO -> "mpeg1video";
                case MPEG2_VIDEO -> "mpeg2video";
                case MPEG4_PART2 -> "mpeg4";
                case RAW_VIDEO -> "rawvideo";
                case THEORA -> "libtheora";
                default -> codec.displayName();
            };
            arguments.addAll(List.of("testsrc2=size=" + (codec == Codec.H263 ? "176x144" : Sources.WIDTH + "x"
                    + Sources.HEIGHT) + ":rate=25:duration=0.48", "-g", "4", "-c:v", encoder));
        } else {
            var encoder = AudioWriterReaderTest.encoder(container, codec);
            if (encoder == null) {
                return List.of();
            }
            var rate = codec == Codec.AMR_NB ? 8000 : codec == Codec.OPUS ? 48_000 : 32_000;
            arguments.addAll(List.of("sine=300:r=" + rate + ":d=0.5", "-af", "aformat=channel_layouts=" + layout));
            arguments.addAll(encoder);
        }
        arguments.addAll(AudioWriterReaderTest.muxer(container));
        var file = Scratch.directory("reader").resolve("control-" + key.replaceAll("[^A-Za-z0-9_.-]", "_") + "."
                + container.extension());
        Files.deleteIfExists(file);
        arguments.add(file.toString());
        var written = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, arguments);
        if (written.exitCode() != 0 || !Files.exists(file) || Files.size(file) == 0) {
            return List.of();
        }
        var warnings = new ArrayList<>(Reading.warnings(Oracle.execute(Oracle.Tool.FFPROBE, Duration.ofMinutes(1),
                null, List.of("-v", "warning", "-show_streams", "-show_packets", file.toString())).stderr()));
        if (codec == Codec.MJPEG) {
            // it misses the end marker of pictures whose Huffman tables are made for them: djpeg decides (whole)
            warnings.add("EOI missing, emulating");
        }
        warnings.addAll(Reading.warnings(Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, List.of("-v",
                "warning", "-i", file.toString(), "-f", "null", "-")).stderr()));
        return List.copyOf(warnings);
    }

    /**
     * States that the reference decoder of JPEG reads every picture of a file without a warning, down to its end
     * marker.
     *
     * @param run the run
     * @param file the file of Motion JPEG
     */
    static void wholePictures(CaseRun run, java.nio.file.Path file) throws Exception {
        var directory = Scratch.directory("reader");
        for (var old = 0; old < 64; old++) {
            Files.deleteIfExists(directory.resolve("picture-" + old + ".jpg"));
        }
        run.ask(Oracle.Tool.FFMPEG, "-v", "info", "-y", "-i", file.toString(), "-c", "copy", "-start_number", "0",
                directory.resolve("picture-%d.jpg").toString());
        var count = 0;
        for (var picture = directory.resolve("picture-0.jpg"); Files.exists(picture); picture = directory.resolve(
                "picture-" + ++count + ".jpg")) {
            var bytes = Files.readAllBytes(picture);
            var answer = run.ask(Oracle.Tool.DJPEG, "-outfile", directory.resolve("picture.ppm").toString(), "-verbose",
                    picture.toString());
            run.expect("whole-pictures", bytes[bytes.length - 2] == (byte) 0xFF && bytes[bytes.length - 1] == (byte)
                    0xD9 && !answer.stderr().contains("Premature") && !answer.stderr().contains("Corrupt"),
                    "picture " + count + ": " + answer.stderr());
        }
        run.expect("whole-pictures.asked", count > 0, "no picture came out of the file");
    }
}

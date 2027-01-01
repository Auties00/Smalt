package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.Codec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/** Asks ffmpeg and, for HEVC, the reference decoder HM what they make of a stream. */
final class VideoJudges {
    /** The streams one run of ffmpeg decodes, so that hundreds of cuts do not take hundreds of processes. */
    private static final int BATCH = 12;

    /** A frame of an outside decoder. */
    record Frame(long pts, String hash) {
    }

    private VideoJudges() {
        throw new AssertionError();
    }

    private static String decoder(Codec codec) {
        return switch (codec) {
            case H264 -> "h264";
            case HEVC -> "hevc";
            case VP8 -> "vp8";
            case VP9 -> "vp9";
            case AV1 -> "libdav1d";
            default -> throw new IllegalStateException(codec.toString());
        };
    }

    /** {@return the decoder of another project that settles a difference, or {@code null}; HM does it for HEVC} */
    static String second(Codec codec) {
        return switch (codec) {
            case VP8 -> "libvpx";
            case VP9 -> "libvpx-vp9";
            case AV1 -> "libaom-av1";
            default -> null;
        };
    }

    private static List<String> input(String decoder, Path file) {
        // one thread, so that the frames after an error do not depend on the machine; the rest is the default
        return List.of("-threads", "1", "-copyts", "-c:v", decoder, "-i", file.toString());
    }

    /**
     * Returns the frames ffmpeg shows by default of each of some streams. The times are taken before the muxer, which
     * changes those that do not increase.
     */
    static List<List<Frame>> ffmpeg(CaseRun run, CodedVideo video, List<List<CodedVideo.Coded>> streams)
            throws IOException {
        return ffmpeg(run, video, streams, decoder(video.codec));
    }

    /** Returns the frames ffmpeg shows with a decoder of a name. */
    static List<List<Frame>> ffmpeg(CaseRun run, CodedVideo video, List<List<CodedVideo.Coded>> streams,
                                    String decoder) throws IOException {
        var directory = Files.createTempDirectory(Scratch.directory("harness-join"), "ffmpeg-");
        try {
            var out = new ArrayList<List<Frame>>();
            for (var start = 0; start < streams.size(); start += BATCH) {
                var batch = streams.subList(start, Math.min(streams.size(), start + BATCH));
                var arguments = new ArrayList<>(List.of("-v", "error", "-nostats", "-progress", "pipe:1", "-y"));
                for (var i = 0; i < batch.size(); i++) {
                    var file = directory.resolve(i + ".ivf");
                    Files.write(file, video.ivf(batch.get(i)));
                    arguments.addAll(input(decoder, file));
                }
                for (var i = 0; i < batch.size(); i++) {
                    // the errors of a damaged stream are its subject, not a failure of the tool
                    var times = directory.resolve(i + ".pts").toString().replace('\\', '/');
                    arguments.addAll(List.of("-map", i + ":v", "-fps_mode", "passthrough", "-vf",
                            "metadata=mode=add:key=k:value=1,metadata=mode=print:file=" + times, "-max_error_rate", "1",
                            "-f", "framehash", "-hash", "md5",
                            directory.resolve(i + ".txt").toString()));
                }
                run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
                for (var i = 0; i < batch.size(); i++) {
                    var hashes = Files.readAllLines(directory.resolve(i + ".txt")).stream()
                            .filter(line -> !line.startsWith("#")).map(line -> line.split(",")[5].strip()).toList();
                    var times = Files.readAllLines(directory.resolve(i + ".pts")).stream()
                            .filter(line -> line.startsWith("frame:"))
                            .map(line -> Long.parseLong(line.replaceFirst(".*\\bpts:(-?\\d+).*", "$1"))).toList();
                    if (hashes.isEmpty() || hashes.size() != times.size()) {
                        throw new IllegalStateException("ffmpeg shows " + hashes.size() + " frames at " + times.size()
                                + " times; the last key frame is one at least");
                    }
                    var frames = new ArrayList<Frame>();
                    for (var frame = 0; frame < hashes.size(); frame++) {
                        frames.add(new Frame(times.get(frame), hashes.get(frame)));
                    }
                    out.add(frames);
                }
            }
            return out;
        } finally {
            delete(directory);
        }
    }

    /** Returns what ffmpeg complains about in a stream, empty when it sees nothing wrong. */
    static String complaints(CodedVideo video, List<CodedVideo.Coded> stream) throws IOException {
        var directory = Files.createTempDirectory(Scratch.directory("harness-join"), "complaints-");
        try {
            var file = directory.resolve("stream.ivf");
            Files.write(file, video.ivf(stream));
            var arguments = new ArrayList<>(List.of("-v", "error", "-err_detect", "+crccheck+bitstream+buffer"));
            arguments.addAll(input(decoder(video.codec), file));
            arguments.addAll(List.of("-max_error_rate", "1", "-fps_mode", "passthrough", "-f", "null", "-"));
            var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), null, arguments);
            return complaints(result, "h264|hevc|vp8|vp9|libdav1d|vist#|\\w+/");
        } finally {
            delete(directory);
        }
    }

    /**
     * Returns the lines of an ffmpeg run that decoders of some names wrote. The muxer complains too, about times that
     * do not increase, which is not the matter here.
     *
     * @throws IllegalStateException if ffmpeg failed for another reason, which says nothing of the stream
     */
    static String complaints(Oracle.Result result, String decoders) {
        var lines = result.stderr().lines().filter(line -> line.matches("\\[(" + decoders + "|dec:).*"))
                .collect(Collectors.joining("\n"));
        if (result.exitCode() != 0 && lines.isEmpty()) {
            throw new IllegalStateException("ffmpeg exited with " + result.exitCode() + ": " + result.stderr());
        }
        return lines.replaceAll(" @ (0x)?[0-9a-f]+]", "]");
    }

    /** Returns the complaints that are not among those about the untouched stream, which some decoders have too. */
    static String without(String complaints, String usual) {
        var left = new ArrayList<>(complaints.lines().toList());
        usual.lines().forEach(left::remove);
        return String.join("\n", left);
    }

    /**
     * Returns the hashes of the frames HM shows of an HEVC stream without its last packet, in output order: what
     * the key frame there drops of the frames before it is no matter then.
     *
     * @throws IOException if it does not run
     * @throws IllegalStateException if it refuses the stream
     */
    static List<String> hm(CaseRun run, CodedVideo video, List<CodedVideo.Coded> stream, int frameBytes)
            throws IOException {
        if (video.codec != Codec.HEVC) {
            throw new IllegalArgumentException(video.codec.toString());
        }
        var directory = Files.createTempDirectory(Scratch.directory("harness-join"), "hm-");
        try {
            var file = directory.resolve("stream.hevc");
            try (var out = Files.newOutputStream(file)) {
                for (var packet : stream.subList(0, stream.size() - 1)) {
                    out.write(packet.data());
                }
            }
            var output = directory.resolve("frames.yuv");
            var log = new String(run.judge(Oracle.Tool.HMDEC, "-b", file.toString(), "-o", output.toString(), "-d",
                    "0"), StandardCharsets.UTF_8);
            if (!Files.exists(output) && log.contains("Total Time") && !log.contains("POC ")) {
                // it decoded to the end and found no picture to start at
                return List.of();
            }
            if (!Files.exists(output) || Files.size(output) % frameBytes != 0) {
                throw new IllegalStateException("HM wrote no whole frames of " + frameBytes + " bytes: " + log);
            }
            var hashes = new ArrayList<String>();
            try (var in = Files.newInputStream(output)) {
                for (var frame = in.readNBytes(frameBytes); frame.length > 0; frame = in.readNBytes(frameBytes)) {
                    hashes.add(HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(frame)));
                }
            } catch (java.security.NoSuchAlgorithmException exception) {
                throw new IllegalStateException(exception);
            }
            return hashes;
        } finally {
            delete(directory);
        }
    }

    private static void delete(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            for (var file : files.toList()) {
                Files.deleteIfExists(file);
            }
        }
        Files.deleteIfExists(directory);
    }
}

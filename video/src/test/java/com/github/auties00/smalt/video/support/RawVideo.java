package com.github.auties00.smalt.video.support;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Tolerance;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared helpers of the video tests: demuxing fixtures, laying decoded pictures out like ffmpeg's raw video, running
 * ffmpeg as a decoding oracle and measuring the difference.
 */
public final class RawVideo {
    private RawVideo() {
    }

    public record Stream(VideoTrack track, List<Packet> packets) {
    }

    public static Stream demux(Path file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Fixtures.read(file)))) {
            var track = (VideoTrack) demuxer.tracks().stream().filter(VideoTrack.class::isInstance).findFirst().orElseThrow();
            var packets = new ArrayList<Packet>();
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                if (packet.trackId() == track.id()) {
                    packets.add(packet);
                }
            }
            return new Stream(track, packets);
        }
    }

    /** Lays a picture out as ffmpeg's planar raw video: Y, U, V (and A), 16-bit little-endian above 8 bits. */
    public static byte[] raw(Picture picture, boolean withAlpha) {
        var out = new ByteArrayOutputStream();
        switch (picture) {
            case Yuv16Picture yuv -> {
                plane16(out, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                plane16(out, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                plane16(out, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                if (withAlpha && yuv.alpha() != null) {
                    plane16(out, yuv.alpha(), yuv.alphaStride(), yuv.width(), yuv.height());
                }
            }
            case YuvPicture yuv -> {
                plane8(out, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                plane8(out, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                plane8(out, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                if (withAlpha && yuv.alpha() != null) {
                    plane8(out, yuv.alpha(), yuv.alphaStride(), yuv.width(), yuv.height());
                }
            }
            case Rgba16Picture rgba -> {
                // ffmpeg's gbrp order: G, B, R planes
                for (var channel : new int[]{1, 2, 0}) {
                    for (var y = 0; y < rgba.height(); y++) {
                        for (var x = 0; x < rgba.width(); x++) {
                            var v = rgba.pixels()[y * rgba.stride() + x * 4 + channel] & 0xFFFF;
                            out.write(v & 0xFF);
                            out.write(v >>> 8);
                        }
                    }
                }
            }
            default -> throw new IllegalArgumentException(picture.toString());
        }
        return out.toByteArray();
    }

    private static void plane16(ByteArrayOutputStream out, short[] plane, int stride, int width, int height) {
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var v = plane[y * stride + x];
                out.write(v & 0xFF);
                out.write((v >>> 8) & 0xFF);
            }
        }
    }

    private static void plane8(ByteArrayOutputStream out, byte[] plane, int stride, int width, int height) {
        for (var y = 0; y < height; y++) {
            out.write(plane, y * stride, width);
        }
    }

    /**
     * Decodes the first video stream of a file with ffmpeg as raw video of a pixel format: its first {@code frames}
     * frames, or all of them when {@code frames} is 0.
     */
    public static byte[] ffmpegDecode(Path file, String pixelFormat, int frames) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "error", "-i", file.toString(), "-map", "0:v:0"));
        if (frames > 0) {
            arguments.addAll(List.of("-frames:v", Integer.toString(frames)));
        }
        arguments.addAll(List.of("-f", "rawvideo", "-pix_fmt", pixelFormat, "-fps_mode", "passthrough", "-"));
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), arguments);
    }

    /** Returns the PSNR of two raw buffers of samples of the given byte width and peak value. */
    public static double psnr(byte[] expected, byte[] actual, boolean wide, int peak) {
        if (expected.length != actual.length) {
            throw new AssertionError("sizes differ: " + expected.length + " vs " + actual.length);
        }
        double sum = 0;
        long count = 0;
        if (wide) {
            for (var i = 0; i < expected.length; i += 2) {
                var a = (expected[i] & 0xFF) | (expected[i + 1] & 0xFF) << 8;
                var b = (actual[i] & 0xFF) | (actual[i + 1] & 0xFF) << 8;
                sum += (double) (a - b) * (a - b);
                count++;
            }
        } else {
            for (var i = 0; i < expected.length; i++) {
                var d = (expected[i] & 0xFF) - (actual[i] & 0xFF);
                sum += d * d;
                count++;
            }
        }
        if (sum == 0) {
            return Double.POSITIVE_INFINITY;
        }
        return 10 * Math.log10((double) peak * peak / (sum / count));
    }

    /**
     * Measures two raw buffers of 8-bit samples, or of little-endian 16-bit samples ({@code wide}), whose largest
     * value is {@code peak}.
     */
    public static Tolerance.Difference difference(byte[] expected, byte[] actual, boolean wide, int peak) {
        if (expected.length != actual.length) {
            throw new AssertionError("sizes differ: " + expected.length + " vs " + actual.length);
        }
        var accumulator = new Tolerance.Accumulator(peak, peak);
        if (wide) {
            for (var i = 0; i + 1 < expected.length; i += 2) {
                accumulator.add(i / 2, (expected[i] & 0xFF) | (expected[i + 1] & 0xFF) << 8,
                        (actual[i] & 0xFF) | (actual[i + 1] & 0xFF) << 8);
            }
        } else {
            for (var i = 0; i < expected.length; i++) {
                accumulator.add(i, expected[i] & 0xFF, actual[i] & 0xFF);
            }
        }
        return accumulator.result();
    }
}

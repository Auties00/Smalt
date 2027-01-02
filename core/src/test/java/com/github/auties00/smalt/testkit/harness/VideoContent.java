package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.video.VideoReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The pictures of a coded video, in the order they are shown, as an outside decoder finds them: whatever its times are,
 * a file holds the pictures it was given.
 */
public final class VideoContent {
    private VideoContent() {
        throw new AssertionError();
    }

    /**
     * States what the pictures of a file have to be. All video codecs but Motion-JPEG define every sample of a decoded
     * picture, so Smalt and ffmpeg have to find the same ones; ITU-T T.81 lets an inverse transform be off by one, so two
     * decoders by two. And a picture, coded with whatever loss, is still more like the one it was made of than like any
     * other of the video. Chroma, which a low rate blurs more than a picture moves it, may look like that of a picture
     * close by, but not like one four pictures away, nor like the other chroma plane.
     *
     * @param run the run
     * @param file the file, of one 8-bit 4:2:0 video
     * @param sources the pictures given to the encoder, in the order they are shown
     * @param exact whether the codec defines every sample
     */
    public static void judge(CaseRun run, Path file, List<YuvPicture> sources, boolean exact) throws Exception {
        var width = sources.getFirst().width();
        var height = sources.getFirst().height();
        List<byte[]> theirs;
        try {
            theirs = ffmpeg(run, file, width, height);
        } catch (IOException | IllegalStateException refused) {
            run.expect("content.decodes", false, "ffmpeg does not decode every picture: " + refused.getMessage());
            return;
        }
        run.expect("content.count", theirs.size() == sources.size(), "ffmpeg decodes " + theirs.size()
                + " pictures, written " + sources.size());
        if (theirs.size() != sources.size()) {
            // every one after the missing one would be named too
            return;
        }
        var given = sources.stream().map(VideoContent::planes).toList();
        for (var index = 0; index < Math.min(theirs.size(), given.size()); index++) {
            var other = nearest(theirs.get(index), given, width * height);
            var swapped = swapped(theirs.get(index), given.get(index), width * height);
            if (other[0] != index || Math.abs(other[1] - index) > 3 || swapped) {
                run.expect("content.source", false, "picture " + index + " is most like the one given as " + other[0]
                        + " in its luma and " + other[1] + " in its chroma" + (swapped ? ", whose planes changed places" : ""));
                break;
            }
        }
        run.checked("content.source");
        var ours = smalt(file);
        run.expect("content.smalt-count", ours.size() == theirs.size(), "Smalt decodes " + ours.size()
                + " pictures, ffmpeg " + theirs.size());
        for (var index = 0; index < Math.min(ours.size(), theirs.size()); index++) {
            var at = mismatch(ours.get(index), theirs.get(index), exact ? 0 : 2);
            if (at >= 0) {
                run.expect("content.samples", false, "picture " + index + " differs from ffmpeg's from sample " + at
                        + " on: " + (ours.get(index)[at] & 0xFF) + " against " + (theirs.get(index)[at] & 0xFF));
                break;
            }
        }
        run.checked("content.samples");
    }

    /** Decodes a file with ffmpeg, which ends with an error at the first thing it finds wrong: 8 bits, 4:2:0. */
    public static List<byte[]> ffmpeg(CaseRun run, Path file, int width, int height) throws IOException {
        // the times are for other rules: each picture gets its number, so that none is left out or shown twice
        var bytes = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-xerror", "-err_detect", "explode", "-i",
                file.toString(), "-map", "0:v:0", "-vf", "setpts=N", "-fps_mode", "passthrough", "-f", "rawvideo",
                "-pix_fmt", "yuv420p", "-");
        var size = width * height + 2 * ((width + 1) / 2) * ((height + 1) / 2);
        if (bytes.length % size != 0) {
            throw new IllegalStateException(bytes.length + " bytes are no whole pictures of " + width + "x" + height);
        }
        var pictures = new ArrayList<byte[]>();
        for (var from = 0; from < bytes.length; from += size) {
            pictures.add(Arrays.copyOfRange(bytes, from, from + size));
        }
        return pictures;
    }

    private static List<byte[]> smalt(Path file) throws Exception {
        var pictures = new ArrayList<byte[]>();
        try (var reader = VideoReader.open(MediaSource.of(file))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                pictures.add(planes((YuvPicture) frame.picture()));
            }
        }
        return pictures;
    }

    /** {@return the samples of a 4:2:0 picture, plane after plane, without what lies between its rows} */
    public static byte[] planes(YuvPicture picture) {
        var width = picture.width();
        var height = picture.height();
        var halfWidth = (width + 1) / 2;
        var halfHeight = (height + 1) / 2;
        var samples = new byte[width * height + 2 * halfWidth * halfHeight];
        for (var row = 0; row < height; row++) {
            System.arraycopy(picture.y(), row * picture.yStride(), samples, row * width, width);
        }
        for (var row = 0; row < halfHeight; row++) {
            System.arraycopy(picture.u(), row * picture.uvStride(), samples, width * height + row * halfWidth,
                    halfWidth);
            System.arraycopy(picture.v(), row * picture.uvStride(), samples, width * height + (halfHeight + row)
                    * halfWidth, halfWidth);
        }
        return samples;
    }

    private static int mismatch(byte[] ours, byte[] theirs, int step) {
        for (var at = 0; at < ours.length; at++) {
            if (Math.abs((ours[at] & 0xFF) - (theirs[at] & 0xFF)) > step) {
                return at;
            }
        }
        return -1;
    }

    /** Returns whether the two chroma planes are more like each other's source than like their own. */
    private static boolean swapped(byte[] shown, byte[] given, int luma) {
        var chroma = (shown.length - luma) / 2;
        var own = 0L;
        var other = 0L;
        for (var at = luma; at < shown.length; at++) {
            var same = (shown[at] & 0xFF) - (given[at] & 0xFF);
            var across = (shown[at] & 0xFF) - (given[at < luma + chroma ? at + chroma : at - chroma] & 0xFF);
            own += same * same;
            other += across * across;
        }
        return own >= other;
    }

    /** Returns the given picture nearest in luma, and the one nearest in chroma. */
    private static int[] nearest(byte[] shown, List<byte[]> given, int luma) {
        var best = new long[]{Long.MAX_VALUE, Long.MAX_VALUE};
        var found = new int[2];
        for (var index = 0; index < given.size(); index++) {
            for (var chroma = 0; chroma < 2; chroma++) {
                var error = 0L;
                for (var at = chroma == 0 ? 0 : luma; at < (chroma == 0 ? luma : shown.length); at++) {
                    var difference = (shown[at] & 0xFF) - (given.get(index)[at] & 0xFF);
                    error += difference * difference;
                }
                if (error < best[chroma]) {
                    best[chroma] = error;
                    found[chroma] = index;
                }
            }
        }
        return found;
    }
}

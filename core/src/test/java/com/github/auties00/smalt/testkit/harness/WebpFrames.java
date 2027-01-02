package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The pictures of an animated WebP file as libwebp's own tools give them: webpmux lists the frames and takes them out,
 * dwebp decodes each, and they are put on the canvas as RFC 9649 section 2.7.1.1 says.
 */
public final class WebpFrames {
    private static final Pattern CANVAS = Pattern.compile("Canvas size: (\\d+) x (\\d+)");

    // number, width, height, alpha, x offset, y offset, duration, dispose, blend
    private static final Pattern FRAME = Pattern.compile("^\\s*(\\d+):\\s+(\\d+)\\s+(\\d+)\\s+\\w+\\s+(\\d+)\\s+"
            + "(\\d+)\\s+"
            + "\\d+\\s+(none|background)\\s+(yes|no)\\s", Pattern.MULTILINE);

    private WebpFrames() {
        throw new AssertionError();
    }

    /**
     * Returns the canvas after each frame, one after the other, four bytes a pixel: red, green, blue and alpha.
     *
     * @param run the run, which records the tools as its judges
     * @param file the file
     * @param whole whether every frame has to cover the canvas without blending, so that nothing is composed here
     * @return the pixels
     */
    public static byte[] decode(CaseRun run, Path file, boolean whole) throws Exception {
        var info = new String(run.judge(Oracle.Tool.WEBPMUX, "-info", file.toString()), StandardCharsets.UTF_8);
        var size = CANVAS.matcher(info);
        if (!size.find()) {
            throw new IllegalStateException("webpmux names no canvas: " + info);
        }
        var width = Integer.parseInt(size.group(1));
        var height = Integer.parseInt(size.group(2));
        var frames = FRAME.matcher(info).results().toList();
        var canvas = new byte[width * height * 4];
        var pictures = new byte[canvas.length * frames.size()];
        var composed = 0;
        for (var index = 0; index < frames.size(); index++) {
            var frame = frames.get(index);
            var columns = Integer.parseInt(frame.group(2));
            var rows = Integer.parseInt(frame.group(3));
            var left = Integer.parseInt(frame.group(4));
            var top = Integer.parseInt(frame.group(5));
            var blend = frame.group(7).equals("yes");
            composed += blend || columns != width || rows != height ? 1 : 0;
            var pixels = pixels(run, file, frame.group(1), columns, rows);
            for (var pixel = 0; pixel < columns * rows; pixel++) {
                var at = ((top + pixel / columns) * width + left + pixel % columns) * 4;
                if (blend) {
                    blend(pixels, pixel * 4, canvas, at);
                } else {
                    System.arraycopy(pixels, pixel * 4, canvas, at, 4);
                }
            }
            System.arraycopy(canvas, 0, pictures, index * canvas.length, canvas.length);
            if (frame.group(6).equals("background")) {
                // to transparent, as libwebp's animation decoder and browsers do, not to the color of the file
                for (var row = top; row < top + rows; row++) {
                    Arrays.fill(canvas, (row * width + left) * 4, (row * width + left + columns) * 4,
                            (byte) 0);
                }
            }
        }
        run.expect("plain.whole", !whole || composed == 0, composed + " frames have to be composed, and the file was"
                + " made to have none");
        return pictures;
    }

    private static byte[] pixels(CaseRun run, Path file, String number, int columns, int rows) throws IOException {
        var single = Scratch.directory("ways").resolve(file.getFileName() + "." + number + ".webp");
        Oracle.run(Oracle.Tool.WEBPMUX, Duration.ofMinutes(1), List.of("-get", "frame", number, file.toString(), "-o",
                single.toString()));
        // a PAM file: a header of lines up to ENDHDR, then red, green, blue and alpha
        var pam = run.judge(Oracle.Tool.DWEBP, "-quiet", single.toString(), "-pam", "-o", "-");
        var start = new String(pam, StandardCharsets.ISO_8859_1).indexOf("ENDHDR\n") + "ENDHDR\n".length();
        if (pam.length - start != columns * rows * 4) {
            throw new IllegalStateException("dwebp gives " + (pam.length - start) + " bytes for frame " + number
                    + " of " + columns + "x" + rows);
        }
        return Arrays.copyOfRange(pam, start, pam.length);
    }

    private static void blend(byte[] source, int from, byte[] canvas, int at) {
        var over = (source[from + 3] & 0xFF) / 255.0;
        var under = (canvas[at + 3] & 0xFF) / 255.0 * (1 - over);
        var alpha = over + under;
        for (var channel = 0; channel < 3 && alpha > 0; channel++) {
            canvas[at + channel] = (byte) Math.round(((source[from + channel] & 0xFF) * over
                    + (canvas[at + channel] & 0xFF) * under) / alpha);
        }
        canvas[at + 3] = (byte) Math.round(alpha * 255);
    }
}

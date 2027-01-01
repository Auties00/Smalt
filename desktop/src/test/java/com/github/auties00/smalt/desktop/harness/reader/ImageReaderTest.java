package com.github.auties00.smalt.desktop.harness.reader;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Stills;
import com.github.auties00.smalt.testkit.harness.Unusual;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.metadata.IIOMetadataNode;
import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.Raster;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The pictures of other tools through ImageIO, by the reader it offers first: the number of images, their size, their
 * depth and their pixels against ffprobe and ffmpeg, with ImageMagick as the tiebreaker, and djxl for JPEG XL.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: ImageIO")
class ImageReaderTest {
    @TestFactory
    @DisplayName("a picture is described as ffprobe describes it")
    Stream<DynamicTest> describe() throws Exception {
        var cases = new ArrayList<Case<Recipe>>();
        for (var image : Stills.stills()) {
            cases.add(new Case<>(image.format(), "still-" + image.options(), image.width(Stills.SMALL)));
        }
        cases.addAll(Unusual.pictures());
        return Check.of(ImageReaderTest.class).cases("image-describe", cases, (recipe, run) ->
                describe(Corpus.file(recipe), run));
    }

    private static void describe(Path file, CaseRun run) throws Exception {
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            var readers = ImageIO.getImageReaders(input);
            run.expect("reader", readers.hasNext(), "no reader takes it");
            if (!readers.hasNext()) {
                return;
            }
            var reader = readers.next();
            try {
                reader.setInput(input);
                run.measure("reader", reader.getClass().getSimpleName());
                var count = reader.getNumImages(true);
                var image = reader.read(0);
                var depth = image.getSampleModel().getSampleSize(0);
                // a late acTL chunk makes ffprobe take an APNG for a PNG too, unless it is told
                var animation = file.toString().endsWith(".apng");
                var answer = animation ? run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-f", "apng",
                        "-count_frames", "-show_streams", "-of", "json", file.toString()) : run.judgeJson(
                        Oracle.Tool.FFPROBE, "-v", "error", "-count_frames", "-show_streams", "-of", "json",
                        file.toString());
                // an AVIF sequence has its still picture as a stream of its own
                Object stream = null;
                for (var candidate : Json.list(answer, "streams")) {
                    if (stream == null || frames(candidate) > frames(stream)) {
                        stream = candidate;
                    }
                }
                decided(run, "size", image.getWidth() + "x" + image.getHeight(), Json.at(stream, "width") + "x"
                        + Json.at(stream, "height"), () -> identify(run, file, "%wx%h\n").getFirst());
                decided(run, "images", Integer.toString(count), String.valueOf(Json.at(stream, "nb_read_frames")),
                        () -> animation ? String.valueOf(Json.at(run.judgeJson(Oracle.Tool.EXIFTOOL, "-j", "-n",
                                "-AnimationFrames", file.toString()), 0, "AnimationFrames"))
                                : identify(run, file, "%n\n").getFirst());
                var format = String.valueOf(Json.at(stream, "pix_fmt"));
                // the depth of the samples in memory: 16 bits for every depth over 8
                decided(run, "depth", depth > 8 ? "16" : "8", format.matches(".*(9|10|12|14|16|48|64)[lb]e|.*f32le")
                        ? "16" : "8", () -> Integer.parseInt(identify(run, file, "%z\n").getFirst().strip()) > 8
                        ? "16" : "8");
                if (file.toString().endsWith(".jxl")) {
                    // cjxl codes with loss unless it is told otherwise, which it is for all but the plain row
                    var lossy = Stills.stills().stream().anyMatch(still -> still.format().equals("jxl") && still.options().equals("defaults")
                            && lossy(still, file));
                    same(run, file, reader, count, lossy);
                }
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * States that every frame of a JPEG XL file has every pixel of the reference decoder's, at its place: a frame that comes
     * twice or is moved by a pixel has the same size and depth. Where the file is lossy, two right decoders differ by the
     * rounding of their transforms.
     */
    private static void same(CaseRun run, Path file, javax.imageio.ImageReader reader, int count, boolean lossy) throws Exception {
        var shown = decoded(run, file);
        var first = reader.read(0);
        var width = first.getWidth();
        var height = first.getHeight();
        var theirs = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-f", demuxer(shown), "-i", shown.toString(),
                "-fps_mode", "passthrough", "-pix_fmt", "rgba64le", "-f", "rawvideo", "-")).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        run.expect("pixels.frames", theirs.remaining() == 8L * width * height * count, count + " frames, djxl gives " + theirs.remaining()
                / (8.0 * width * height));
        if (theirs.remaining() != 8L * width * height * count) {
            return;
        }
        // without loss a step of 8 bits, as 16 bits are cut or rounded to them, and half a one; three with it
        var most = lossy ? 3 * 257 : 385;
        for (var frame = 0; frame < count; frame++) {
            var raster = reader.read(frame).getRaster();
            var bands = raster.getNumBands();
            var wrong = 0;
            var worst = 0.0;
            var place = "";
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    for (var channel = 0; channel < 4; channel++) {
                        // grey, grey with alpha, color, color with alpha
                        var band = channel == 3 ? bands % 2 == 0 ? bands - 1 : -1 : bands < 3 ? 0 : channel;
                        var ours = band < 0 ? 65_535.0 : raster.getSampleDouble(x, y, band) * 65_535
                                / ((1L << raster.getSampleModel().getSampleSize(band)) - 1);
                        var off = Math.abs(ours - (theirs.getShort(8 * ((frame * height + y) * width + x) + 2 * channel) & 0xFFFF));
                        if (off > most) {
                            wrong++;
                            if (off > worst) {
                                worst = off;
                                place = "channel " + channel + " at " + x + "," + y;
                            }
                        }
                    }
                }
            }
            run.expect("pixels", wrong == 0, "frame " + frame + ": " + wrong + " samples of " + 4 * width * height
                    + " differ from the reference decoder's, the most by " + Math.round(worst) + " of 65535, " + place);
        }
    }

    private static boolean lossy(Stills.Image still, Path file) {
        try {
            return Corpus.file(still.width(Stills.SMALL)).equals(file);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * The delays of the frames of a written animation, in milliseconds: multiples of the 10 ms of GIF, all different.
     */
    private static final List<Integer> DELAYS = List.of(70, 200, 50, 130);

    /**
     * One written file.
     *
     * @param format the name of the writer
     * @param extension the extension of the file
     * @param frames the number of images
     * @param deep whether the images have 16 bits
     */
    record Written(String format, String extension, int frames, boolean deep) {
    }

    @TestFactory
    @DisplayName("a written picture is read as what was written")
    Stream<DynamicTest> write() throws Exception {
        var cases = new ArrayList<Case<Written>>();
        for (var format : List.of("webp:webp", "apng:png", "smalt-gif:gif", "jxl:jxl", "avif:avif", "heic:heic",
                "smalt-tiff:tiff", "ico:ico", "smalt-bmp:bmp")) {
            var fields = format.split(":");
            cases.add(new Case<>(fields[0], "still", new Written(fields[0], fields[1], 1, false)));
            if (List.of("png", "tiff", "jxl", "avif").contains(fields[1])) {
                cases.add(new Case<>(fields[0], "still-16-bit", new Written(fields[0], fields[1], 1, true)));
            }
            if (!fields[1].equals("bmp")) {
                cases.add(new Case<>(fields[0], "sequence", new Written(fields[0], fields[1], DELAYS.size(), false)));
            }
        }
        return Check.of(ImageReaderTest.class).cases("image-write", cases, ImageReaderTest::write);
    }

    private static void write(Written written, CaseRun run) throws Exception {
        var file = Scratch.directory("reader").resolve("image-" + written.hashCode() + "." + written.extension());
        Files.deleteIfExists(file);
        var writer = ImageIO.getImageWritersByFormatName(written.format()).next();
        try (var output = ImageIO.createImageOutputStream(file.toFile())) {
            writer.setOutput(output);
            var parameters = writer.getDefaultWriteParam();
            if (written.frames() == 1) {
                writer.write(null, new IIOImage(picture(0, written.deep()), null, null), parameters);
            } else {
                writer.prepareWriteSequence(null);
                for (var frame = 0; frame < written.frames(); frame++) {
                    var image = picture(frame, false);
                    var metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image),
                            parameters);
                    var root = new IIOMetadataNode(SMALT);
                    var animation = new IIOMetadataNode("Animation");
                    animation.setAttribute("frameIndex", Integer.toString(frame));
                    animation.setAttribute("timestampMillis", "0");
                    animation.setAttribute("delayMillis", Integer.toString(DELAYS.get(frame)));
                    animation.setAttribute("loopCount", "3");
                    root.appendChild(animation);
                    metadata.mergeTree(SMALT, root);
                    writer.writeToSequence(new IIOImage(image, null, metadata), parameters);
                }
                writer.endWriteSequence();
            }
        } finally {
            writer.dispose();
        }
        var pages = written.extension().equals("tiff") || written.extension().equals("ico");
        var shown = file;
        if (written.extension().equals("jxl") && written.frames() > 1) {
            // ffprobe gives the frames of an animated JPEG XL no times: the reference decoder rewrites them as an APNG
            shown = decoded(run, file);
        }
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-count_frames", "-show_streams",
                "-show_packets", "-of", "json", shown.toString());
        var streams = Json.list(answer, "streams");
        var stream = streams.stream().max(java.util.Comparator.comparingInt(ImageReaderTest::frames)).orElseThrow();
        // ffprobe gives the coded size of a HEIC picture, without the crop of its clap property
        decided(run, "size", WIDTH + "x" + HEIGHT, Json.at(stream, "width") + "x" + Json.at(stream, "height"),
                () -> identify(run, file, "%wx%h\n").getFirst());
        // ffmpeg reads the first page of a TIFF or an icon only, and no animated WebP
        decided(run, "images", Integer.toString(written.frames()), Integer.toString(frames(stream)),
                () -> identify(run, file, "%n\n").getFirst());
        if (written.deep()) {
            var format = String.valueOf(Json.at(stream, "pix_fmt"));
            run.expect("depth", format.matches(".*(9|10|12|14|16|48|64)[lb]e|.*f32le"), "written 16 bits, ffprobe"
                    + " reads " + format);
        }
        if (written.frames() > 1 && !pages) {
            var index = Json.at(stream, "index").toString();
            var animated = written.extension().equals("webp");
            var base = Json.at(stream, "time_base").toString().split("/");
            var delays = new ArrayList<Long>();
            if (animated) {
                // ImageMagick counts them in hundredths or in thousandths of a second, depending on its version
                java.util.regex.Pattern.compile("(?m)^ *\\d+: +\\d+ +\\d+ +\\S+ +\\d+ +\\d+ +(\\d+) ").matcher(new String(run.judge(
                        Oracle.Tool.WEBPMUX, "-info", file.toString()), StandardCharsets.UTF_8)).results().forEach(frame ->
                        delays.add(Long.parseLong(frame.group(1))));
            } else {
                // in the order they are shown, which is not the one they are coded in
                Json.list(answer, "packets").stream().filter(packet -> index.equals(Json.at(packet, "stream_index")
                        .toString())).sorted(java.util.Comparator.comparingDouble(packet -> Double.parseDouble(
                                Json.at(packet, "pts").toString()))).forEach(packet -> delays.add(Math.round(1000
                                * Double.parseDouble(Json.at(packet, "duration").toString())
                                * Double.parseDouble(base[0]) / Double.parseDouble(base[1]))));
            }
            run.expect("delays", delays.equals(DELAYS.stream().map(Integer::longValue).toList()), "written " + DELAYS
                    + ", read " + delays);
            var plays = Json.at(run.judgeJson(Oracle.Tool.EXIFTOOL, "-j", "-n", "-AnimationIterations",
                    "-AnimationPlays", "-AnimationLoopCount", shown.toString()), 0);
            // the extension of a GIF counts the repeats after the first time
            var loops = written.extension().equals("gif") ? "2" : "3";
            for (var tag : List.of("AnimationIterations", "AnimationPlays", "AnimationLoopCount")) {
                if (Json.at(plays, tag) != null) {
                    run.expect("loops", loops.equals(Json.at(plays, tag).toString()), "written 3 plays, ExifTool reads "
                            + Json.at(plays, tag));
                }
            }
        }
        content(run, file, written.extension().equals("jxl") && written.frames() == 1 ? decoded(run, file) : shown, written);
        if (List.of("png", "tiff", "ico", "bmp").contains(written.extension())) {
            // these are lossless by default
            pixels(run, file, written);
        }
    }

    private static final String SMALT = "com_github_auties00_smalt_image_1.0";
    private static final int WIDTH = 71;
    private static final int HEIGHT = 43;

    /**
     * A picture without any symmetry, so that a flip or a swap of two channels shows. The frames differ so much that no
     * lossy encoder may join two of them.
     */
    private static BufferedImage picture(int frame, boolean deep) {
        var image = deep ? new BufferedImage(new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_sRGB),
                false, false, Transparency.OPAQUE, DataBuffer.TYPE_USHORT), Raster.createInterleavedRaster(
                DataBuffer.TYPE_USHORT, WIDTH, HEIGHT, 3, null), false, null)
                : new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                image.getRaster().setPixel(x, y, sample(x, y, frame, deep));
            }
        }
        return image;
    }

    private static int[] sample(int x, int y, int frame, boolean deep) {
        return deep ? new int[]{x * 900 + 17, y * 1500 + 3, (x + y) * 550 + 5}
                : new int[]{x * 3 + 10, (y * 5 + 60 * frame) % 256, 255 - x - y};
    }

    /**
     * The least peak signal to noise ratio of a decoded picture over the written one, in dB. The worst of these
     * formats, a GIF of 256 colors with dithering, keeps about 30 dB; red in the place of blue, or another frame, is
     * under 15 dB.
     */
    private static final double SAME_PICTURE = 22;

    /** States that every picture of a file is the one that was written there, in its colors. */
    private static void content(CaseRun run, Path file, Path shown, Written written) throws Exception {
        for (var frame = 0; frame < written.frames(); frame++) {
            byte[] bytes;
            if (written.extension().equals("heic") && written.frames() > 1 || written.extension().equals("avif")
                    && written.frames() > 1 || written.extension().equals("jxl")
                    || written.extension().equals("png") && written.frames() > 1) {
                // ImageMagick reads the first picture of these sequences only; the crop of a HEIC is at the far sides
                var arguments = new ArrayList<>(List.of("-v", "error"));
                if (!written.extension().equals("heic") && !written.extension().equals("avif")) {
                    arguments.addAll(List.of("-f", demuxer(shown)));
                }
                arguments.addAll(List.of("-i", shown.toString(), "-map", written.extension().equals("heic")
                        || written.extension().equals("avif") ? "0:v:1" : "0:v:0", "-vf", "select=eq(n\\," + frame
                        + "),format=rgb24,crop=" + WIDTH + ":" + HEIGHT + ":0:0", "-frames:v", "1", "-f", "rawvideo",
                        "-"));
                bytes = run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
            } else {
                // a page or a frame, over the frames before it where they show through
                bytes = frame == 0 ? run.judge(Oracle.Tool.MAGICK, file + "[0]", "-alpha", "off", "-depth", "8",
                        "rgb:-") : run.judge(Oracle.Tool.MAGICK, file + "[0-" + frame + "]", "-coalesce", "-delete",
                        "0--2", "-alpha", "off", "-depth", "8", "rgb:-");
            }
            if (bytes.length != WIDTH * HEIGHT * 3) {
                run.expect("content", false, "picture " + frame + " has " + bytes.length + " bytes");
                continue;
            }
            var sum = error(bytes, frame, written, 0, 0);
            var ratio = sum == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(255.0 * 255 * 3 * WIDTH * HEIGHT / sum);
            run.measure("content." + frame, ratio);
            run.expect("content", ratio >= SAME_PICTURE, "picture " + frame + ": " + ratio + " dB");
            // whatever a lossy coder leaves of it, no other place fits better
            for (var moved : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                var other = error(bytes, frame, written, moved[0], moved[1]);
                var here = error(bytes, frame, written, moved[0], moved[1], 0, 0);
                if (here > other && here > 20 * step(frame, written, moved[0], moved[1])) {
                    // what the coder lost is so much more than a pixel's step that the better place is chance
                    run.measure("place.undecided", "picture " + frame);
                    continue;
                }
                run.expect("place", here <= other, "picture " + frame + " fits better " + moved[0] + " to the right and " + moved[1]
                        + " down: " + other + ", at its place " + here);
            }
        }
    }

    /** Returns the sum of the squared errors of a picture against the one written, moved by some pixels. */
    private static double error(byte[] bytes, int frame, Written written, int right, int down) {
        return error(bytes, frame, written, right, down, right, down);
    }

    /** Returns what a move by some pixels alone makes of a written picture. */
    private static double step(int frame, Written written, int right, int down) {
        var bytes = new byte[3 * WIDTH * HEIGHT];
        for (var at = 0; at < WIDTH * HEIGHT; at++) {
            var sample = sample(at % WIDTH, at / WIDTH, frame, written.deep());
            for (var channel = 0; channel < 3; channel++) {
                bytes[3 * at + channel] = (byte) (written.deep() ? sample[channel] >> 8 : sample[channel]);
            }
        }
        return error(bytes, frame, written, right, down);
    }

    /** Returns it over the pixels that both have when it is moved by some. */
    private static double error(byte[] bytes, int frame, Written written, int right, int down, int x0, int y0) {
        var sum = 0.0;
        for (var y = Math.max(0, down); y < HEIGHT + Math.min(0, down); y++) {
            for (var x = Math.max(0, right); x < WIDTH + Math.min(0, right); x++) {
                var sample = sample(x - x0, y - y0, frame, written.deep());
                for (var channel = 0; channel < 3; channel++) {
                    var wanted = written.deep() ? sample[channel] >> 8 : sample[channel];
                    var difference = wanted - (bytes[3 * (y * WIDTH + x) + channel] & 0xFF);
                    sum += difference * difference;
                }
            }
        }
        return sum;
    }

    private static void pixels(CaseRun run, Path file, Written written) throws Exception {
        var bytes = run.judge(Oracle.Tool.MAGICK, file + "[0]", "-alpha", "off", "-depth", "16", "-endian", "LSB",
                "rgb:-");
        run.expect("pixel-count", bytes.length == WIDTH * HEIGHT * 6, bytes.length + " bytes");
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                var sample = sample(x, y, 0, written.deep());
                for (var channel = 0; channel < 3; channel++) {
                    var position = 6 * (y * WIDTH + x) + 2 * channel;
                    var read = bytes[position] & 0xFF | (bytes[position + 1] & 0xFF) << 8;
                    var wanted = written.deep() ? sample[channel] : sample[channel] * 257;
                    if (read != wanted) {
                        run.expect("pixels", false, "channel " + channel + " at " + x + "," + y + ": written "
                                + wanted + ", ImageMagick reads " + read);
                        return;
                    }
                }
            }
        }
        run.expect("pixels", true, "");
    }

    private static int frames(Object stream) {
        var frames = String.valueOf(Json.at(stream, "nb_read_frames"));
        return frames.matches("\\d+") ? Integer.parseInt(frames) : 0;
    }

    /** Asks the tiebreaker. */
    private interface Tiebreaker {
        String ask() throws Exception;
    }

    /** States that a value is ffprobe's, or that ImageMagick sides with Smalt. */
    private static void decided(CaseRun run, String rule, String ours, String theirs, Tiebreaker third)
            throws Exception {
        if (ours.equals(theirs)) {
            run.expect(rule, true, "");
            return;
        }
        var other = third.ask();
        run.measure(rule + ".magick", other);
        run.expect(rule, ours.equals(other), ours + ", ffprobe reads " + theirs + ", ImageMagick " + other);
    }

    /** Returns what the reference decoder makes of a JPEG XL file, which not every build of ImageMagick reads, as an APNG. */
    private static Path decoded(CaseRun run, Path file) throws Exception {
        var decoded = Scratch.directory("reader").resolve(file.getFileName() + ".apng");
        Files.deleteIfExists(decoded);
        run.ask(Oracle.Tool.DJXL, file.toString(), decoded.toString());
        return decoded;
    }

    /** The name by which ffmpeg reads a PNG file with an animation, or one without, which it does not take for the other. */
    private static String demuxer(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains("acTL") ? "apng" : "png_pipe";
    }

    private static List<String> identify(CaseRun run, Path file, String format) throws Exception {
        if (file.toString().endsWith(".jxl")) {
            var decoded = decoded(run, file);
            var stream = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-f", demuxer(decoded),
                    "-count_frames", "-show_streams", "-of", "json", decoded.toString()), "streams", 0);
            return List.of(switch (format) {
                case "%wx%h\n" -> Json.at(stream, "width") + "x" + Json.at(stream, "height");
                case "%n\n" -> String.valueOf(Json.at(stream, "nb_read_frames"));
                case "%z\n" -> String.valueOf(Json.at(stream, "pix_fmt")).matches(".*(16|48|64)[lb]e") ? "16" : "8";
                default -> throw new IllegalArgumentException(format);
            });
        }
        return new String(run.judge(Oracle.Tool.MAGICK, "identify", "-format", format, file.toString()),
                StandardCharsets.UTF_8).lines().toList();
    }
}

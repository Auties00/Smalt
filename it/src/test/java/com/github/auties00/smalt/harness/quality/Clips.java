package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The material: 320x240 clips at 30 frames a second and pictures, in 4:2:0 and limited-range BT.601, which every
 * encoder here codes without a conversion, so that the samples compared are those that were coded.
 */
final class Clips {
    static final int WIDTH = 320;
    static final int HEIGHT = 240;
    static final int RATE = 30;

    /** What a plane without an error counts, in dB of PSNR: about one sample in 15 off by one level. */
    static final double LOSSLESS = 60;

    static final int PICTURE_WIDTH = 768;
    static final int PICTURE_HEIGHT = 512;

    /** The frames of the clips coded at a constant quality: two of the longest frame groups, of 16, and the first. */
    static final int FRAMES = 33;

    /** The frames of each part of {@link #mix()}: one second. */
    static final int PART = 30;

    /** The description of every clip and picture. */
    static final ColorInfo COLOR = ColorInfo.BT601_LIMITED;

    /**
     * The filters every picture passes before ffmpeg compares it: paired by its order, since a raw stream has no times,
     * and without its color description. ffmpeg converts pictures of different descriptions, and a source without one
     * is different from a stream that names what the source is.
     */
    static final String SAMPLES = "settb=1/30,setpts=N,setparams=range=tv:color_primaries=unknown:color_trc=unknown"
            + ":colorspace=unknown";

    /** Gives the frames the rate of the clips, whatever theirs was. */
    private static final String CLOCK = "settb=1/" + RATE + ",setpts=N,";

    private static final String SCALE = "scale=" + WIDTH + ":" + HEIGHT + ":flags=lanczos+accurate_rnd+bitexact";

    private static final List<String> WORDS = List.of("public", "static", "final", "class", "media", "frame", "int",
            "return", "packet", "stream", "encoder", "window", "buffer", "for", "if", "new", "long", "value", "index",
            "offset", "length", "source", "table", "rate", "block", "size", "read", "write", "open", "close", "void");

    private Clips() {
        throw new AssertionError();
    }

    /** {@return the clips of one kind of content each, by the name of the kind} */
    static Map<String, Recipe> videos() {
        var clips = new LinkedHashMap<String, Recipe>();
        clips.put("natural", natural(FRAMES));
        clips.put("pan", raw("stock480.yuv", 640, 480, 0, FRAMES, ""));
        clips.put("talking", talking(FRAMES));
        clips.put("screen", screen(FRAMES));
        clips.put("flat", flat(FRAMES));
        clips.put("entropy", entropy(FRAMES));
        clips.put("grain", raw("kriste480.yuv", 640, 480, 0, FRAMES, ",noise=alls=14:allf=t+u:all_seed=7"));
        clips.put("cuts", joined(List.of(natural(9), talking(9), raw("foreman.yuv", 352, 288, 60, 9, ""),
                raw("stock480.yuv", 640, 480, 100, 9, ""))));
        return clips;
    }

    /** The kinds of content {@link #mix()} joins, in order. */
    static final List<String> MIX = List.of("talking", "screen", "automaton", "natural", "flat", "entropy");

    /** {@return a clip of six seconds in which easy and hard content follow each other} */
    static Recipe mix() {
        return joined(List.of(talking(PART), screen(PART), lavfi("cellauto=s=" + WIDTH + "x" + HEIGHT + ":r=" + RATE
                + ":rule=110:random_seed=1", PART, ""), natural(PART), flat(PART), entropy(PART)));
    }

    private static Recipe natural(int frames) {
        // 40 frames in, past the fade at the start of the sequence
        return Recipe.tool(Oracle.Tool.FFMPEG, "y4m", List.of(Recipe.hosted("720p50_parkrun_ter.y4m")), arguments(
                List.of("-i", "{0}"), "trim=start_frame=40," + CLOCK + "crop=960:720," + SCALE, frames));
    }

    private static Recipe talking(int frames) {
        return raw("johnny480.yuv", 640, 480, 0, frames, "");
    }

    /** A few hues that move slowly and smoothly, and shapes of one color. */
    private static Recipe flat(int frames) {
        return lavfi("gradients=s=" + WIDTH + "x" + HEIGHT + ":r=" + RATE
                + ":c0=0x203060:c1=0xf0b070:n=2:seed=3:speed=0.02:type=radial", frames,
                "drawbox=x=30:y=40:w=80:h=60:color=0x40a060:t=fill,"
                        + "drawbox=x='180+floor(t*30)':y=130:w=50:h=70:color=0xc03030:t=fill,");
    }

    /** Detail at every scale that grows and never repeats, with noise over it. */
    private static Recipe entropy(int frames) {
        return lavfi("mandelbrot=s=" + WIDTH + "x" + HEIGHT + ":r=" + RATE, frames,
                "noise=alls=10:allf=t:all_seed=5,");
    }

    /** An editor: a sidebar, text that jumps up a line at a time, a title bar and a window that is dragged. */
    static Recipe screen(int frames) {
        return lavfi("color=white:s=" + WIDTH + "x" + HEIGHT + ":r=" + RATE, frames, editor(1) + ",");
    }

    private static String editor(int scale) {
        var font = Conformance.directory().resolve("vectors").resolve("dejavu-DejaVuSans.ttf").toString()
                .replace('\\', '/').replace(":", "\\:");
        return ("drawbox=x=0:y=0:w=S(76):h=S(240):color=0x2b2b2b:t=fill,"
                + "drawtext=fontfile='" + font + "':text='" + text(22, 8, 3)
                + "':fontsize=9:fontcolor=0xd0d0d0:x=5:y=6:expansion=none,"
                + "drawtext=fontfile='" + font + "':text='" + text(60, 38 * scale, 7)
                + "':fontsize=10:fontcolor=black:x=S(76)+6:y=20-12*floor(n/10):expansion=none,"
                + "drawbox=x=0:y=0:w=S(320):h=14:color=0x3c6eb4:t=fill,"
                + "drawbox=x='S(150)+2*mod(floor(t*30),60)':y=S(150):w=S(90):h=S(50):color=0xf0c040:t=fill")
                .transform(filters -> java.util.regex.Pattern.compile("S\\((\\d+)\\)").matcher(filters)
                        .replaceAll(number -> Integer.toString(scale * Integer.parseInt(number.group(1)))));
    }

    /** Returns lines of words, the same for a seed. */
    private static String text(int lines, int width, long seed) {
        var random = new Random(seed);
        var text = new StringBuilder();
        for (var line = 0; line < lines; line++) {
            var words = new StringBuilder("  ".repeat(random.nextInt(4)));
            while (words.length() < width) {
                words.append(WORDS.get(random.nextInt(WORDS.size()))).append(' ');
            }
            text.append(words.toString().stripTrailing()).append('\n');
        }
        return text.toString();
    }

    /** Returns frames of a raw clip of the hosted data, whose contents the manifest of the clips pins. */
    private static Recipe raw(String name, int width, int height, int start, int frames, String filters) {
        // without a conversion a clip of 480 lines keeps its samples but for the scaling
        return Recipe.tool(Oracle.Tool.FFMPEG, "y4m", List.of(), arguments(List.of("-f", "rawvideo", "-pix_fmt",
                "yuv420p", "-s", width + "x" + height, "-r", Integer.toString(RATE), "-i",
                Conformance.clips().resolve(name).toString()), "trim=start_frame=" + start + "," + CLOCK + SCALE
                + filters, frames));
    }

    private static Recipe lavfi(String source, int frames, String filters) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "y4m", List.of(), arguments(List.of("-f", "lavfi", "-i", source),
                filters + "scale=out_color_matrix=bt601:out_range=tv", frames));
    }

    private static String[] arguments(List<String> input, String filters, int frames) {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y"));
        arguments.addAll(input);
        arguments.addAll(List.of("-vf", filters + ",fps=" + RATE, "-frames:v", Integer.toString(frames), "-pix_fmt",
                "yuv420p", "-color_range", "tv",
                "-fflags", "+bitexact", "{out}"));
        return arguments.toArray(String[]::new);
    }

    private static Recipe joined(List<Recipe> clips) {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y"));
        for (var i = 0; i < clips.size(); i++) {
            arguments.addAll(List.of("-i", "{" + i + "}"));
        }
        arguments.addAll(List.of("-filter_complex", "concat=n=" + clips.size() + ":v=1,fps=" + RATE,
                "-color_range", "tv", "-fflags", "+bitexact", "{out}"));
        return Recipe.tool(Oracle.Tool.FFMPEG, "y4m", clips, arguments.toArray(String[]::new));
    }

    /** {@return the pictures of one kind of content each, 768x512, by the name of the kind} */
    static Map<String, Recipe> pictures() {
        var pictures = new LinkedHashMap<String, Recipe>();
        pictures.put("photo", photo("avif-Xiph-fruits_2layer_thumbsize_layer1.png"));
        pictures.put("detail", photo("avif-Xiph-quebec_3layer_op2_layer2.png"));
        pictures.put("grain", photo("avif-Xiph-abandoned_filmgrain_layer1.png"));
        pictures.put("dark", photo("avif-libavif-weld_16bit.png"));
        pictures.put("screen", still("color=white:s=768x512:r=1", editor(2) + ","));
        pictures.put("flat", still("gradients=s=768x512:r=1:c0=0x203060:c1=0xf0b070:n=2:seed=3:type=radial",
                "drawbox=x=80:y=90:w=200:h=150:color=0x40a060:t=fill,"));
        pictures.put("entropy", still("mandelbrot=s=768x512:r=1:start_scale=0.05", "noise=alls=10:all_seed=5,"));
        return pictures;
    }

    private static Recipe photo(String vector) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "png", List.of(Recipe.hosted(vector)), "-v", "error", "-y", "-i", "{0}",
                "-vf", "crop=" + PICTURE_WIDTH + ":" + PICTURE_HEIGHT + ",format=rgb24", "-frames:v", "1",
                "-fflags", "+bitexact", "{out}");
    }

    private static Recipe still(String source, String filters) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "png", List.of(), "-v", "error", "-y", "-f", "lavfi", "-i", source,
                "-vf", filters + "format=rgb24", "-frames:v", "1", "-fflags", "+bitexact", "{out}");
    }

    /** Returns the PSNR of a plane from what ffmpeg prints, at most {@link #LOSSLESS}. */
    static double plane(String value) {
        return value.equals("inf") ? LOSSLESS : Math.min(LOSSLESS, Double.parseDouble(value));
    }

    /**
     * Reads a file of 4:2:0 frames of 8 bits.
     *
     * @param recipe the recipe of the file
     * @return the frames
     */
    static List<YuvPicture> frames(Recipe recipe) throws Exception {
        return frames(Corpus.file(recipe));
    }

    static List<YuvPicture> frames(Path file) throws Exception {
        var bytes = Files.readAllBytes(file);
        var position = 0;
        while (bytes[position] != '\n') {
            position++;
        }
        var header = new String(bytes, 0, position++, StandardCharsets.US_ASCII);
        if (!header.startsWith("YUV4MPEG2") || !header.contains(" C420jpeg") || header.contains("FULL")) {
            throw new IllegalStateException(file + " is not 4:2:0 of limited range: " + header);
        }
        var width = field(header, 'W');
        var height = field(header, 'H');
        var luma = width * height;
        var frames = new ArrayList<YuvPicture>();
        while (position < bytes.length) {
            while (bytes[position++] != '\n') {
                // the header of a frame carries nothing here
            }
            frames.add(YuvPicture.builder().size(width, height).chromaFormat(ChromaFormat.YUV420).color(COLOR)
                    .luma(Arrays.copyOfRange(bytes, position, position + luma), width)
                    .chroma(Arrays.copyOfRange(bytes, position + luma, position + luma * 5 / 4),
                            Arrays.copyOfRange(bytes, position + luma * 5 / 4, position + luma * 3 / 2), width / 2)
                    .build());
            position += luma * 3 / 2;
        }
        return frames;
    }

    private static int field(String header, char name) {
        return Arrays.stream(header.split(" ")).skip(1).filter(field -> field.charAt(0) == name)
                .mapToInt(field -> Integer.parseInt(field.substring(1))).findFirst().orElseThrow();
    }
}

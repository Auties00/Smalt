package com.github.auties00.smalt.harness.content;

import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Samples16;
import com.github.auties00.smalt.testkit.harness.PictureJudge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Every sample of the pictures Smalt writes and reads, in all four channels and at the depth the file has, beside what
 * an outside tool makes of the same file.
 */
@Tag("harness")
@Tag("harness-content")
@DisplayName("Content of pictures")
class PictureContentTest {
    /** Not a multiple of any block, so that the last one of each row and column is cut. */
    private static final int WIDTH = 67;

    private static final int HEIGHT = 45;

    private static final int FRAMES = 4;

    private static final long LASTS = 40_000;

    /**
     * How well a picture coded with loss has to agree between two decoders, in decibels: every sample off by one of 255,
     * as the rounding of a transform and of a color conversion leaves it, is 48, and some are off by two
     * ({@code PlainPictures}).
     */
    private static final double AGREES = 45;

    /** The same for JPEG: Smalt reads the samples of libjpeg-turbo, so hardly one may be off. */
    private static final double SAME = 60;

    /** How much larger than cwebp's a picture may be that one predictor foretells: today both are of one size to the byte. */
    private static final double LARGER = 1.001;

    /**
     * A file and what is in it.
     *
     * @param format the format
     * @param bits the bits of a sample of the source
     * @param alpha the alpha of the source, of {@link Samples16#ALPHAS}
     * @param content what the source shows, of {@link Samples16#CONTENTS}
     * @param lossless whether the file has to hold the source itself
     * @param frames how many pictures it holds, 1 for a still
     */
    record Input(ImageFormat format, int bits, String alpha, String content, boolean lossless, int frames) {
        /** ffmpeg, the judge of HEIC, cuts a side that chroma does not divide to an even one. */
        int width() {
            return format == ImageFormat.HEIC ? WIDTH + 1 : WIDTH;
        }

        int height() {
            return format == ImageFormat.HEIC ? HEIGHT + 1 : HEIGHT;
        }

        List<Samples16> sources() {
            return IntStream.range(0, frames).mapToObj(frame -> Samples16.of(content, alpha, width(), height(), bits,
                    frame)).toList();
        }

        String name() {
            return (lossless ? "lossless-" : "lossy-") + bits + "-" + content + "-" + alpha + (frames > 1
                    ? "-animated" : "");
        }

        String extension() {
            return switch (format) {
                case JPEG -> "jpg";
                case PNG -> frames > 1 ? "apng" : "png";
                default -> format.name().toLowerCase(java.util.Locale.ROOT);
            };
        }
    }

    private static boolean deep(ImageFormat format) {
        return List.of(ImageFormat.PNG, ImageFormat.TIFF, ImageFormat.JXL, ImageFormat.AVIF, ImageFormat.HEIC)
                .contains(format);
    }

    private static List<Case<Input>> inputs(boolean written) {
        var cases = new ArrayList<Case<Input>>();
        for (var format : ImageFormat.values()) {
            if (!Images.isEncodable(format)) {
                continue;
            }
            for (var animated : List.of(false, true)) {
                if (animated && !Images.isAnimationEncodable(format)) {
                    continue;
                }
                // the writers of animations take pictures of 8 bits
                for (var bits : deep(format) && !(written && animated) ? List.of(8, 16) : List.of(8)) {
                    for (var lossless : List.of(true, false)) {
                        if (lossless ? List.of(ImageFormat.JPEG, ImageFormat.HEIC, ImageFormat.AVIF).contains(format)
                                : List.of(ImageFormat.PNG, ImageFormat.TIFF, ImageFormat.BMP, ImageFormat.ICO,
                                ImageFormat.GIF).contains(format)) {
                            continue;
                        }
                        for (var content : Samples16.CONTENTS) {
                            // what a coder with loss leaves of noise need not be like it, nor what a palette of 256 does
                            if (!lossless && List.of("noise", "ramp", "clouds").contains(content) || format == ImageFormat.GIF
                                    && !content.equals("few-colors")) {
                                continue;
                            }
                            for (var alpha : format == ImageFormat.JPEG ? List.of("solid") : format == ImageFormat.GIF
                                    ? List.of("solid", "holes") : Samples16.ALPHAS) {
                                var input = new Input(format, bits, alpha, content, lossless, animated ? FRAMES : 1);
                                if (written || outside(input)) {
                                    cases.add(new Case<>(input.extension(), input.name(), input));
                                }
                            }
                        }
                    }
                }
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("what Smalt writes is what it was given, for an outside reader and for its own")
    Stream<DynamicTest> written() throws Exception {
        return Check.of(PictureContentTest.class).cases("write", inputs(true), (input, run) -> {
            var file = Scratch.directory("content").resolve(input.name() + "." + input.extension());
            Files.deleteIfExists(file);
            var options = input.lossless() && List.of(ImageFormat.WEBP, ImageFormat.JXL).contains(input.format())
                    ? ImageEncoderOptions.lossless() : ImageEncoderOptions.defaults();
            var sources = input.sources();
            if (input.frames() == 1) {
                Files.write(file, Images.encode(sources.getFirst().picture(input.bits()), input.format(), options));
            } else {
                try (var sink = MediaSink.of(file); var writer = Images.openAnimationWriter(input.format(), input.width(),
                        input.height(), options, sink)) {
                    for (var source : sources) {
                        writer.write((RgbaPicture) source.picture(8), LASTS);
                    }
                    writer.finish();
                }
            }
            var theirs = PictureJudge.decode(run, file, input.format(), input.frames(), !input.alpha().equals("solid"), input.bits() > 8, input.width(), input.height());
            for (var frame = 0; frame < Math.min(theirs.size(), sources.size()); frame++) {
                // colors that change from pixel to pixel are lost where chroma is halved: only the waves are wide enough
                var difference = input.lossless() ? theirs.get(frame).differs(sources.get(frame), 0) : input.content().equals("waves")
                        ? theirs.get(frame).unlike(sources.get(frame)) : null;
                run.expect(input.lossless() ? "content.exact" : "content.source", difference == null, "picture " + frame
                        + ": " + difference);
            }
            read(run, input, file, theirs);
            Files.delete(file);
        });
    }

    @TestFactory
    @DisplayName("what another encoder wrote is read as an outside reader reads it")
    Stream<DynamicTest> others() throws Exception {
        return Check.of(PictureContentTest.class).cases("read", inputs(false), (input, run) -> {
            var file = Scratch.directory("content").resolve("other-" + input.name() + "." + input.extension());
            Files.deleteIfExists(file);
            encode(input, file);
            read(run, input, file, PictureJudge.decode(run, file, input.format(), input.frames(), !input.alpha().equals("solid"), input.bits() > 8, input.width(), input.height()));
            Files.delete(file);
        });
    }

    /**
     * A picture that one of the fourteen predictors of lossless WebP foretells and no other: each pixel is what the
     * predictor says, and here and there something else.
     *
     * @param mode the number of the predictor in the specification
     */
    private static Samples16 foretold(int mode, int width, int height) {
        var random = new java.util.Random(mode);
        var values = new int[width * height * 4];
        for (var at = 0; at < values.length; at++) {
            var channel = at % 4;
            if (channel == 3) {
                values[at] = 255;
                continue;
            }
            var x = at / 4 % width;
            var y = at / 4 / width;
            var other = random.nextInt(8) == 0 ? random.nextInt(256) : 0;
            if (x == 0 || y == 0) {
                values[at] = random.nextInt(256);
                continue;
            }
            var row = width * 4;
            // right of the last pixel of the row above comes the first one of this row
            values[at] = foretell(mode, values, at - 4, at - row, at - row - 4, at - row + 4, channel) + other & 255;
        }
        for (var at = 0; at < values.length; at++) {
            values[at] *= 257;
        }
        return new Samples16(width, height, values);
    }

    private static int foretell(int mode, int[] values, int left, int top, int corner, int right, int channel) {
        var l = values[left];
        var t = values[top];
        var c = values[corner];
        var r = values[right];
        return switch (mode) {
            case 0 -> 0;
            case 1 -> l;
            case 2 -> t;
            case 3 -> r;
            case 4 -> c;
            case 5 -> ((l + r) / 2 + t) / 2;
            case 6 -> (l + c) / 2;
            case 7 -> (l + t) / 2;
            case 8 -> (c + t) / 2;
            case 9 -> (t + r) / 2;
            case 10 -> ((l + c) / 2 + (t + r) / 2) / 2;
            case 11 -> {
                var toLeft = 0;
                var toTop = 0;
                for (var other = -channel; other < 3 - channel; other++) {
                    toLeft += Math.abs(values[top + other] - values[corner + other]);
                    toTop += Math.abs(values[left + other] - values[corner + other]);
                }
                yield toLeft < toTop ? l : t;
            }
            case 12 -> Math.clamp(l + t - c, 0, 255);
            case 13 -> Math.clamp((l + t) / 2 + ((l + t) / 2 - c) / 2, 0, 255);
            default -> throw new IllegalArgumentException("predictor " + mode);
        };
    }

    @TestFactory
    @DisplayName("a picture that one predictor of lossless WebP foretells is written as small as cwebp writes it")
    Stream<DynamicTest> foretold() throws Exception {
        var cases = new ArrayList<Case<Integer>>();
        // rows of whole vectors, and rows shorter than any vector
        for (var width : List.of(256, 4)) {
            IntStream.range(0, 14).forEach(mode -> cases.add(new Case<>("webp", "predictor-" + mode + "-" + width + "-wide",
                    mode << 16 | width)));
        }
        return Check.of(PictureContentTest.class).cases("foretold", cases, (input, run) -> {
            var width = input & 0xFFFF;
            var height = 16384 / width;
            var source = foretold(input >> 16, width, height);
            var ours = Scratch.directory("content").resolve("foretold-" + input + ".webp");
            var theirs = ours.resolveSibling("foretold-" + input + "-judge.webp");
            var raw = ours.resolveSibling("foretold-" + input + ".raw");
            var png = ours.resolveSibling("foretold-" + input + ".png");
            try {
                Files.write(ours, Images.encode(source.picture(8), ImageFormat.WEBP, ImageEncoderOptions.lossless()));
                // eight bits as they are: what narrows them rounds some to another value
                var bytes = new byte[source.values().length];
                for (var at = 0; at < bytes.length; at++) {
                    bytes[at] = (byte) source.values()[at];
                }
                Files.write(raw, bytes);
                Oracle.run(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(1), List.of("-v", "error", "-y", "-f", "rawvideo",
                        "-pix_fmt", "rgba", "-s", width + "x" + height, "-i", raw.toString(), "-pix_fmt", "rgba", png.toString()));
                Oracle.run(Oracle.Tool.CWEBP, java.time.Duration.ofMinutes(1), List.of("-quiet", "-lossless", "-exact",
                        png.toString(), "-o", theirs.toString()));
                var difference = PictureJudge.decode(run, ours, ImageFormat.WEBP, 1, false, false, width, height).getFirst()
                        .differs(source, 0);
                run.expect("content.exact", difference == null, difference);
                var size = Files.size(ours);
                var judge = Files.size(theirs);
                run.measure("size", size);
                run.measure("size.judge", judge);
                run.expect("size", size <= judge * LARGER, "Smalt writes " + size + " bytes, cwebp " + judge);
            } finally {
                for (var path : List.of(ours, theirs, raw, png)) {
                    Files.deleteIfExists(path);
                }
            }
        });
    }

    /** States that Smalt finds the pictures the outside reader found, at their depth and narrowed to 8 bits. */
    private static void read(CaseRun run, Input input, Path file, List<Samples16> theirs) throws Exception {
        run.expect("content.count", theirs.size() == input.frames(), "the judge finds " + theirs.size()
                + " pictures, not " + input.frames());
        var info = Images.probe(file);
        run.expect("probe", info.format() == input.format() && info.width() == input.width() && info.height() == input.height() && info.animated()
                == input.frames() > 1 && (info.frameCount() == input.frames() || info.frameCount() == -1), info + " of " + input);
        // what can be clear is a matter of the file: a format may keep an alpha in which everything is solid
        run.expect("probe.alpha", info.hasAlpha() || input.alpha().equals("solid"), info + " of " + input);
        for (var deep : List.of(true, false)) {
            var ours = smalt(input, file, deep);
            var name = deep ? "read" : "read-8";
            // ImageDecoderOptions.highBitDepth and the readers say which animations keep more than 8 bits: not those of JPEG XL
            var narrowed = input.bits() > 8 && (!deep || input.format() == ImageFormat.JXL && input.frames() > 1);
            run.expect(name + ".count", ours.size() == theirs.size(), "Smalt finds " + ours.size()
                    + " pictures, the judge " + theirs.size());
            var least = Double.POSITIVE_INFINITY;
            for (var frame = 0; frame < Math.min(ours.size(), theirs.size()); frame++) {
                var picture = ours.get(frame);
                var agrees = picture.agrees(theirs.get(frame));
                least = Math.min(least, agrees);
                if (input.lossless()) {
                    // a sample of 16 bits that is narrowed to 8 is off by half a step of 8 bits, or by a whole one
                    var step = narrowed ? 257 : 0;
                    var difference = picture.differs(theirs.get(frame), step);
                    run.expect(name + ".exact", difference == null, "picture " + frame + ": " + difference);
                } else {
                    run.expect(name + ".close", agrees >= (input.format() == ImageFormat.JPEG ? SAME : AGREES), "picture " + frame + " agrees with the judge's by "
                            + agrees + " dB");
                    var error = Math.sqrt(picture.error(3, theirs.get(frame), 3, 0, 0));
                    // alpha is a plane of its own that no color conversion rounds; ffmpeg merges that of HEIC with 8 bits
                    run.expect(name + ".alpha", error <= (narrowed || input.format() == ImageFormat.HEIC && input.bits() > 8 ? 257 : 2), "picture " + frame + " has an alpha that is off by "
                            + error + " of 65535");
                }
            }
            run.measure(name + ".decibels", least == Double.POSITIVE_INFINITY ? 999 : least);
        }
    }

    private static List<Samples16> smalt(Input input, Path file, boolean deep) throws Exception {
        var options = ImageDecoderOptions.builder().highBitDepth(deep).build();
        if (input.frames() == 1) {
            return List.of(Samples16.of(Images.decode(file, options).picture()));
        }
        var pictures = new ArrayList<Samples16>();
        try (var source = MediaSource.of(file); var reader = Images.openAnimation(source, options)) {
            if (reader.frameCount() != input.frames() && reader.frameCount() != -1 || reader.width() != input.width() || reader.height() != input.height()) {
                throw new IllegalStateException("the reader says " + reader.frameCount() + " frames of " + reader.width() + "x" + reader
                        .height());
            }
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                pictures.add(Samples16.of(frame.picture()));
            }
        }
        return pictures;
    }

    /** Whether an outside encoder here writes such a file. */
    private static boolean outside(Input input) {
        var animated = input.frames() > 1;
        return switch (input.format()) {
            case ICO -> false;
            case GIF -> input.alpha().equals("solid");
            case BMP -> !animated;
            case HEIC, TIFF, JPEG -> !animated;
            default -> true;
        };
    }

    private static void encode(Input input, Path file) throws Exception {
        var raw = file.resolveSibling(file.getFileName() + ".raw");
        var out = new java.io.ByteArrayOutputStream();
        input.sources().forEach(source -> out.writeBytes(source.bytes()));
        Files.write(raw, out.toByteArray());
        var png = file.resolveSibling(file.getFileName() + "-%d.png");
        var made = new ArrayList<Path>(List.of(raw));
        try {
            var solid = input.alpha().equals("solid");
            var pixels = input.bits() == 8 ? solid ? "rgb24" : "rgba" : solid ? "rgb48be" : "rgba64be";
            var read = List.of("-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgba64le", "-s", input.width() + "x" + input
                            .height(),
                    "-r", "25", "-i", raw.toString());
            var write = switch (input.format()) {
                case PNG -> List.of("-pix_fmt", pixels, "-f", input.frames() > 1 ? "apng" : "image2", "-c:v",
                        input.frames() > 1 ? "apng" : "png", file.toString());
                case TIFF -> List.of("-pix_fmt", pixels.replace("be", "le"), file.toString());
                case BMP -> List.of("-pix_fmt", solid ? "bgr24" : "bgra", file.toString());
                case GIF -> List.of("-filter_complex", "split[a][b];[a]palettegen=reserve_transparent=0[p];[b][p]"
                        + "paletteuse=dither=none", file.toString());
                case JPEG -> List.of("-pix_fmt", "yuvj420p", "-q:v", "3", file.toString());
                default -> List.of("-pix_fmt", pixels, "-start_number", "0", png.toString());
            };
            var all = new ArrayList<>(read);
            all.addAll(write);
            Oracle.run(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(1), all);
            var stills = IntStream.range(0, input.frames()).mapToObj(frame -> png.toString().replace("%d",
                    Integer.toString(frame))).toList();
            stills.forEach(still -> made.add(Path.of(still)));
            var minute = java.time.Duration.ofMinutes(1);
            switch (input.format()) {
                case WEBP -> {
                    if (input.frames() == 1) {
                        Oracle.run(Oracle.Tool.CWEBP, minute, input.lossless() ? List.of("-quiet", "-lossless", "-exact",
                                stills.getFirst(), "-o", file.toString()) : List.of("-quiet", "-q", "90", stills
                                .getFirst(), "-o", file.toString()));
                    } else {
                        var arguments = new ArrayList<>(List.of("-d", "40", input.lossless() ? "-lossless" : "-lossy"));
                        arguments.addAll(stills);
                        arguments.addAll(List.of("-o", file.toString()));
                        Oracle.run(Oracle.Tool.IMG2WEBP, minute, arguments);
                    }
                }
                case JXL -> {
                    var source = stills.getFirst();
                    if (input.frames() > 1) {
                        var apng = file.resolveSibling(file.getFileName() + ".source.apng");
                        made.add(apng);
                        var arguments = new ArrayList<>(read);
                        arguments.addAll(List.of("-pix_fmt", pixels, "-f", "apng", apng.toString()));
                        Oracle.run(Oracle.Tool.FFMPEG, minute, arguments);
                        source = apng.toString();
                    }
                    Oracle.run(Oracle.Tool.CJXL, minute, List.of(source, file.toString(), "-d", input.lossless() ? "0"
                            : "0.5", "--quiet"));
                }
                case AVIF -> {
                    var arguments = new ArrayList<>(List.of("-s", "8", "-q", "90", "--qalpha", "95", "-d",
                            input.bits() == 8 ? "8" : "10", "-y", "444", "--timescale", "25"));
                    arguments.addAll(stills);
                    arguments.add(file.toString());
                    Oracle.run(Oracle.Tool.AVIFENC, minute, arguments);
                }
                case HEIC -> Oracle.run(Oracle.Tool.HEIF_ENC, minute, input.bits() == 8 ? List.of("-q", "90", "-p",
                        "chroma=444", "-o", file.toString(), stills.getFirst()) : List.of("-q", "90", "-b", "10", "-p", "chroma=444", "-o",
                        file.toString(), stills.getFirst()));
                default -> {
                }
            }
            if (!Files.exists(file) || Files.size(file) == 0) {
                throw new IOException("the encoder wrote nothing");
            }
        } finally {
            for (var path : made) {
                Files.deleteIfExists(path);
            }
        }
    }
}

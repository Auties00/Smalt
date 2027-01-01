package com.github.auties00.smalt.harness.content;

import com.github.auties00.smalt.image.Channel16Picture;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Samples16;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.lang.reflect.Array;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Turned, mirrored and cut pictures of every kind, in sizes around those a kernel works in: every sample of every plane
 * is where EXIF 3.0 (section 4.6.5.1.6, Orientation) puts it, and where ffmpeg's filters do.
 */
@Tag("harness")
@Tag("harness-content")
@DisplayName("Content of turned pictures")
class TurnContentTest {
    /** One pixel, one less and one more than 8, 16, 32 and 64, and more than twice 64. */
    private static final int[] SIDES = {1, 2, 3, 7, 8, 9, 15, 16, 17, 31, 32, 33, 47, 63, 64, 65, 130};

    /** A plane of a picture: the numbers of each place, {@code parts} for one pixel. */
    private record Plane(int width, int height, int parts, double[] values) {
        /** Returns the plane as it is seen with an orientation. */
        Plane turned(Orientation orientation) {
            var quarter = orientation.exifCode() >= 5;
            var w = quarter ? height : width;
            var h = quarter ? width : height;
            var turned = new double[values.length];
            for (var y = 0; y < h; y++) {
                for (var x = 0; x < w; x++) {
                    // the code says which sides of what is seen the first row and the first column of the file are
                    var column = switch (orientation.exifCode()) {
                        case 1, 4 -> x;
                        case 2, 3 -> width - 1 - x;
                        case 5, 6 -> y;
                        default -> width - 1 - y;
                    };
                    var row = switch (orientation.exifCode()) {
                        case 1, 2 -> y;
                        case 3, 4 -> height - 1 - y;
                        case 5, 8 -> x;
                        default -> height - 1 - x;
                    };
                    System.arraycopy(values, (row * width + column) * parts, turned, (y * w + x) * parts, parts);
                }
            }
            return new Plane(w, h, parts, turned);
        }

        Plane cut(int x, int y, int w, int h) {
            var cut = new double[w * h * parts];
            for (var row = 0; row < h; row++) {
                System.arraycopy(values, ((y + row) * width + x) * parts, cut, row * w * parts, w * parts);
            }
            return new Plane(w, h, parts, cut);
        }

        /** Returns the plane with each sample repeated, as a picture whose chroma is halved one way is widened. */
        Plane widened(int w, int h) {
            var wide = new double[w * h * parts];
            for (var row = 0; row < h; row++) {
                for (var column = 0; column < w; column++) {
                    wide[row * w + column] = values[Math.min(row * height / h, height - 1) * width
                            + Math.min(w == width ? column : column / 2, width - 1)];
                }
            }
            return new Plane(w, h, parts, wide);
        }

        String differs(Plane other) {
            if (width != other.width || height != other.height || parts != other.parts) {
                return "%dx%d of %d against %dx%d of %d".formatted(width, height, parts, other.width, other.height,
                        other.parts);
            }
            var count = 0;
            var first = -1;
            for (var at = 0; at < values.length; at++) {
                if (values[at] != other.values[at]) {
                    count++;
                    first = first < 0 ? at : first;
                }
            }
            return count == 0 ? null : "%d of %d differ, first at %d,%d part %d: %s against %s".formatted(count,
                    values.length, first / parts % width, first / parts / width, first % parts, values[first],
                    other.values[first]);
        }
    }

    private static List<Case<String>> kinds() {
        return Stream.of("rgba", "rgba16", "yuv420", "yuv422", "yuv440", "yuv444", "yuv400", "yuva420", "yuv420p10", "yuv444p12",
                "yuva420p10", "gray8", "cmyk8", "cmyk16", "gray-float", "rgba-float").map(kind -> new Case<>("picture", kind, kind)).toList();
    }

    @TestFactory
    @DisplayName("a turned picture has every sample in its place")
    Stream<DynamicTest> turn() throws Exception {
        return Check.of(TurnContentTest.class).cases("turn", kinds(), (kind, run) -> {
            for (var orientation : Orientation.values()) {
                for (var width : SIDES) {
                    for (var height : SIDES) {
                        var picture = picture(kind, width, height);
                        compare(run, orientation + "", kind, width, height, expected(picture, orientation), ImageOps.orient(
                                picture, orientation));
                    }
                }
            }
            for (var width : SIDES) {
                for (var height : SIDES) {
                    var picture = picture(kind, width, height);
                    compare(run, "flip-horizontal", kind, width, height, expected(picture, Orientation.FLIP_HORIZONTAL),
                            ImageOps.flipHorizontal(picture));
                    compare(run, "flip-vertical", kind, width, height, expected(picture, Orientation.FLIP_VERTICAL),
                            ImageOps.flipVertical(picture));
                    compare(run, "transpose", kind, width, height, expected(picture, Orientation.TRANSPOSE), ImageOps
                            .transpose(picture));
                }
            }
        });
    }

    @TestFactory
    @DisplayName("a part that is cut out is that part")
    Stream<DynamicTest> cut() throws Exception {
        return Check.of(TurnContentTest.class).cases("crop", kinds(), (kind, run) -> {
            var random = new Random(3);
            var picture = picture(kind, 131, 99);
            var planes = planes(picture);
            for (var index = 0; index < 300; index++) {
                // the documentation moves chroma for an odd corner: even ones are judged here
                var x = random.nextInt(65) * 2;
                var y = random.nextInt(49) * 2;
                var width = 1 + random.nextInt(131 - x);
                var height = 1 + random.nextInt(99 - y);
                var expected = new ArrayList<Plane>();
                for (var plane : planes) {
                    var across = plane.width() == 131 ? 1 : 2;
                    var down = plane.height() == 99 ? 1 : 2;
                    expected.add(plane.cut(x / across, y / down, (width + across - 1) / across, (height + down - 1) / down));
                }
                compare(run, "crop", kind, width, height, expected, ImageOps.crop(picture, x, y, width, height));
            }
        });
    }

    @TestFactory
    @DisplayName("ffmpeg turns a picture into the same")
    Stream<DynamicTest> judged() throws Exception {
        // the filters that do to the stored pixels what each code asks for
        var filters = List.of("null", "hflip", "hflip,vflip", "vflip", "transpose=cclock_flip", "transpose=clock",
                "transpose=clock_flip", "transpose=cclock");
        return Check.of(TurnContentTest.class).cases("turn-judged", Stream.of(Orientation.values()).map(orientation ->
                new Case<>("rgba16", orientation.name().toLowerCase(java.util.Locale.ROOT), orientation)).toList(), (orientation, run) -> {
            var source = Samples16.of("noise", "ramp", 83, 50, 16, 1);
            var file = Scratch.directory("content").resolve("turn-" + orientation + ".raw");
            Files.write(file, source.bytes());
            var theirs = Samples16.of(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgba64le",
                    "-s", "83x50", "-i", file.toString(), "-vf", filters.get(orientation.exifCode() - 1), "-f", "rawvideo",
                    "-pix_fmt", "rgba64le", "-"), orientation.swapsDimensions() ? 50 : 83, orientation.swapsDimensions() ? 83 : 50);
            var difference = Samples16.of(ImageOps.orient(source.picture(16), orientation)).differs(theirs.getFirst(), 0);
            run.expect("turned", difference == null, String.valueOf(difference));
            Files.delete(file);
        });
    }

    private static void compare(CaseRun run, String operation, String kind, int width, int height, List<Plane> expected,
                                Picture result) {
        var found = planes(result);
        String difference = found.size() == expected.size() ? null : found.size() + " planes, not " + expected.size();
        for (var plane = 0; difference == null && plane < expected.size(); plane++) {
            difference = found.get(plane).differs(expected.get(plane));
            if (difference != null) {
                difference = "plane " + plane + ": " + difference;
            }
        }
        var rule = operation.toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        if (difference != null && run.measured(rule)) {
            // one size says it; the report need not hold three hundred
            return;
        } else if (difference != null) {
            run.measure(rule, width + "x" + height);
        }
        run.expect(rule, difference == null, kind + " of " + width + "x" + height
                + ": " + difference);
        run.expect("kind", kind.startsWith("yuv") ? result instanceof YuvPicture || result instanceof Yuv16Picture : result.getClass()
                == picture(kind, 1, 1).getClass(), "a " + kind + " became a " + result.getClass().getSimpleName());
    }

    private static List<Plane> expected(Picture picture, Orientation orientation) {
        var planes = planes(picture);
        var format = picture instanceof YuvPicture yuv ? yuv.chromaFormat() : picture instanceof Yuv16Picture yuv ? yuv
                .chromaFormat() : null;
        var widened = orientation.swapsDimensions() && (format == ChromaFormat.YUV422 || format == ChromaFormat.YUV440);
        return planes.stream().map(plane -> (widened ? plane.widened(picture.width(), picture.height()) : plane).turned(
                orientation)).toList();
    }

    private static List<Plane> planes(Picture picture) {
        return switch (picture) {
            case RgbaPicture rgba -> List.of(plane(rgba.pixels(), rgba.stride(), rgba.width(), rgba.height(), 4));
            case Rgba16Picture rgba -> List.of(plane(rgba.pixels(), rgba.stride(), rgba.width(), rgba.height(), 4));
            case Channel8Picture some -> List.of(plane(some.pixels(), some.stride(), some.width(), some.height(), some
                    .channelCount()));
            case Channel16Picture some -> List.of(plane(some.pixels(), some.stride(), some.width(), some.height(), some
                    .channelCount()));
            case ChannelFloatPicture some -> List.of(plane(some.pixels(), some.stride(), some.width(), some.height(), some
                    .channelCount()));
            case YuvPicture yuv -> yuv(yuv.y(), yuv.u(), yuv.v(), yuv.alpha(), yuv.yStride(), yuv.uvStride(), yuv
                    .alphaStride(), yuv.width(), yuv.height(), yuv.chromaFormat());
            case Yuv16Picture yuv -> yuv(yuv.y(), yuv.u(), yuv.v(), yuv.alpha(), yuv.yStride(), yuv.uvStride(), yuv
                    .alphaStride(), yuv.width(), yuv.height(), yuv.chromaFormat());
        };
    }

    private static List<Plane> yuv(Object y, Object u, Object v, Object alpha, int stride, int uvStride, int alphaStride,
                                   int width, int height, ChromaFormat format) {
        var planes = new ArrayList<Plane>();
        planes.add(plane(y, stride, width, height, 1));
        if (format != ChromaFormat.MONOCHROME) {
            var halfWide = format == ChromaFormat.YUV420 || format == ChromaFormat.YUV422;
            var halfHigh = format == ChromaFormat.YUV420 || format == ChromaFormat.YUV440;
            for (var chroma : List.of(u, v)) {
                planes.add(plane(chroma, uvStride, halfWide ? (width + 1) / 2 : width, halfHigh ? (height + 1) / 2 : height, 1));
            }
        }
        if (alpha != null) {
            planes.add(plane(alpha, alphaStride, width, height, 1));
        }
        return planes;
    }

    private static Plane plane(Object samples, int stride, int width, int height, int parts) {
        var values = new double[width * height * parts];
        for (var row = 0; row < height; row++) {
            for (var column = 0; column < width * parts; column++) {
                values[row * width * parts + column] = Array.getDouble(samples, row * stride + column);
            }
        }
        return new Plane(width, height, parts, values);
    }

    /** Makes a picture of noise, in which no sample is like its neighbor but by chance. */
    private static Picture picture(String kind, int width, int height) {
        var random = new Random(width * 1000L + height);
        var bits = kind.endsWith("p10") ? 10 : kind.endsWith("p12") ? 12 : 8;
        if (kind.startsWith("yuv")) {
            var format = switch (kind.replace("yuva", "yuv").substring(3, 6)) {
                case "420" -> ChromaFormat.YUV420;
                case "422" -> ChromaFormat.YUV422;
                case "440" -> ChromaFormat.YUV440;
                case "444" -> ChromaFormat.YUV444;
                default -> ChromaFormat.MONOCHROME;
            };
            var alpha = kind.startsWith("yuva");
            if (bits == 8) {
                var yuv = YuvPicture.allocate(width, height, format, alpha, ColorInfo.BT601_LIMITED);
                for (var plane : new byte[][]{yuv.y(), yuv.u(), yuv.v(), yuv.alpha()}) {
                    if (plane != null) {
                        random.nextBytes(plane);
                    }
                }
                return yuv;
            }
            var yuv = Yuv16Picture.allocate(width, height, format, bits, alpha, ColorInfo.BT601_LIMITED);
            for (var plane : new short[][]{yuv.y(), yuv.u(), yuv.v(), yuv.alpha()}) {
                for (var at = 0; plane != null && at < plane.length; at++) {
                    plane[at] = (short) random.nextInt(1 << bits);
                }
            }
            return yuv;
        }
        var layout = kind.startsWith("gray") ? PixelLayout.GRAY : kind.startsWith("cmyk") ? PixelLayout.CMYK : PixelLayout.RGBA;
        // rows with a tail that belongs to nobody
        var stride = (kind.startsWith("gray") ? 1 : 4) * width + 8;
        if (kind.endsWith("float")) {
            var pixels = new float[stride * height];
            for (var at = 0; at < pixels.length; at++) {
                pixels[at] = random.nextFloat();
            }
            return ChannelFloatPicture.of(width, height, stride, pixels, layout);
        }
        if (kind.endsWith("16")) {
            var pixels = new short[stride * height];
            for (var at = 0; at < pixels.length; at++) {
                pixels[at] = (short) random.nextInt();
            }
            return kind.equals("rgba16") ? Rgba16Picture.of(width, height, stride, pixels, true) : Channel16Picture.of(width,
                    height, stride, pixels, layout);
        }
        var pixels = new byte[stride * height];
        random.nextBytes(pixels);
        return kind.equals("rgba") ? RgbaPicture.of(width, height, stride, pixels, true) : Channel8Picture.of(width, height,
                stride, pixels, layout);
    }
}

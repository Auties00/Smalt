package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.ways.WaysTest;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Stills;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.testkit.harness.WebpFrames;
import com.github.auties00.smalt.testkit.image.PictureDump;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipFile;

/** The hosted pictures, each against the picture of its set or a decoder of others. */
final class PictureSet {
    private static final Pattern PICTURE = Pattern.compile("(?i).*\\.(png|jpe?g|gif|webp|tiff?|bmp|ico|cur|jxl|hei[cf]|hif|avif)");

    /** The archives of pictures. */
    private static final Pattern PACKED = Pattern.compile("PngSuite-.*\\.tgz|libtiff-pics-.*\\.tar\\.gz|bmpsuite-.*\\.zip");

    private static final ImageDecoderOptions DEEP = ImageDecoderOptions.builder().highBitDepth(true).build();

    /**
     * A picture.
     *
     * @param vector the hosted file
     * @param member its member, or an empty text
     */
    record Shot(String vector, String member) {
        byte[] bytes() throws IOException {
            var file = vector.startsWith("T83_") ? Conformance.archive("itu-t83-compliance").member(vector) : Conformance.vector(
                    vector);
            if (member.isEmpty()) {
                return vector.endsWith(".gz") ? unzipped(file) : Files.readAllBytes(file);
            }
            if (vector.endsWith(".zip")) {
                try (var zip = new ZipFile(file.toFile())) {
                    return zip.getInputStream(zip.getEntry(member)).readAllBytes();
                }
            }
            return tar(unzipped(file), member).getFirst();
        }

        String name() {
            return member.isEmpty() ? vector.replaceFirst("\\.gz$", "") : member;
        }

        String extension() {
            return name().substring(name().lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** How far two conversions of color with other filters may be off where the picture has edges. */
    private static final double COLOR = 4.0 / 255;

    /** The pictures of which no outside decoder here says what they show, and why. */
    private static final java.util.Map<Pattern, String> UNJUDGED = java.util.Map.of(
            Pattern.compile(".*cmyk.*\\.jxl"), "djxl writes the inks of a CMYK picture as if they were red, green and blue, and no tool here applies its profile",
            Pattern.compile(".*_sato_.*\\.avif"), "avifdec shows the base picture, without the sample transform (built without it)",
            Pattern.compile(".*other-nokia-alpha\\.heic"), "the file does not say the range of its colors: libheif takes the"
                    + " narrow one, and Smalt the full one of ISO/IEC 23000-22",
            Pattern.compile(".*nokia-C039\\.heic"), "a cut and a turn of a picture that is a cut of another: no tool gives its planes, and"
                    + " the file does not say the range of its colors",
            Pattern.compile(".*irot_alpha_NOirot\\.avif"), "the color is turned and its alpha is not, which no standard gives a meaning",
            Pattern.compile(".*/b/bad.*\\.bmp"), "a file with an error, which every reader shows in its own way");

    private PictureSet() {
        throw new AssertionError();
    }

    private static byte[] unzipped(Path file) throws IOException {
        try (var input = new GZIPInputStream(Files.newInputStream(file))) {
            return input.readAllBytes();
        }
    }

    /** {@return the bytes of a member of a tape archive, or the names of all pictures in it where none is asked for} */
    private static List<byte[]> tar(byte[] archive, String member) {
        var found = new ArrayList<byte[]>();
        for (var at = 0; at + 512 <= archive.length && archive[at] != 0; ) {
            var name = new String(archive, at, 100, StandardCharsets.ISO_8859_1).split("\0")[0];
            var size = Integer.parseInt(new String(archive, at + 124, 11, StandardCharsets.ISO_8859_1).strip(), 8);
            if (member == null && PICTURE.matcher(name).matches() && size > 0) {
                found.add(name.getBytes(StandardCharsets.ISO_8859_1));
            } else if (name.equals(member)) {
                found.add(Arrays.copyOfRange(archive, at + 512, at + 512 + size));
            }
            at += 512 + (size + 511) / 512 * 512;
        }
        return found;
    }

    static List<Case<Shot>> cases() throws IOException {
        var shots = new ArrayList<Shot>();
        for (var name : Conformance.vectors("")) {
            if (PICTURE.matcher(name.replaceFirst("\\.gz$", "")).matches() && !name.matches("libwebp-.*\\.pam")) {
                shots.add(new Shot(name, ""));
            } else if (PACKED.matcher(name).matches()) {
                if (name.endsWith(".zip")) {
                    try (var zip = new ZipFile(Conformance.vector(name).toFile())) {
                        zip.stream().map(java.util.zip.ZipEntry::getName).filter(entry -> PICTURE.matcher(entry).matches())
                                .forEach(entry -> shots.add(new Shot(name, entry)));
                    }
                } else {
                    tar(unzipped(Conformance.vector(name)), null).forEach(entry -> shots.add(new Shot(name, new String(entry,
                            StandardCharsets.ISO_8859_1))));
                }
            }
        }
        for (var member : Conformance.archive("itu-t83-compliance").members()) {
            if (member.endsWith(".JPG")) {
                shots.add(new Shot(member, ""));
            }
        }
        return shots.stream().map(shot -> new Case<>("image", (shot.member().isEmpty() ? "" : shot.vector().replaceFirst("-.*", "")
                + "/") + shot.name(), shot)).toList();
    }

    /** States that a picture is that of its judge, in every way and after its metadata is removed. */
    static void judge(CaseRun run, Shot shot) throws Exception {
        var directory = Files.createTempDirectory(Scratch.directory("hosted"), "image");
        try {
            // a name without the signs that the tools take for patterns or lists
            var file = Files.write(directory.resolve("picture." + shot.extension()), shot.bytes());
            List<Seen> theirs;
            try {
                theirs = outside(run, shot, file, directory);
            } catch (IllegalStateException | AssertionError | IOException refusal) {
                // one file is made to keep a reader busy for ever
                run.measure("outside.refused", String.valueOf(refusal.getMessage()).strip());
                theirs = List.of();
            }
            DecodedImage image;
            try {
                image = Images.decode(file, DEEP);
            } catch (MediaException refusal) {
                run.measure("refusal", refusal.toString());
                if (refusal instanceof MediaException.LimitExceeded) {
                    throw com.github.auties00.smalt.testkit.Skip.now("input:limit", "the picture has more than the 128 million pixels that the default limits of Smalt allow");
                }
                // a cut that a reader may not leave out has to say so (ISO/IEC 23000-22), and libavif's own test wants a refusal
                // PngSuite marks with an x what is broken, and these compressions are not among those that the documentation names
                var meant = shot.name().matches("(.*/)?x[^/]*\\.png") || refusal instanceof MediaException.Unsupported && String.valueOf(refusal
                        .getMessage()).matches("TIFF compression .* is not supported");
                run.expect("opens", theirs.isEmpty() || meant || shot.name().equals("libavif-clap_irot_imir_non_essential.avif"), "the picture is refused, and another decoder shows it: " + refusal);
                return;
            }
            var unjudged = theirs.isEmpty() ? java.util.Optional.of("no other decoder here shows the picture") : UNJUDGED.entrySet()
                    .stream().filter(entry -> entry.getKey().matcher(shot.name()).matches()).map(java.util.Map.Entry::getValue)
                    .findFirst();
            if (unjudged.isEmpty()) {
                compare(run, shot, image, theirs, file);
                orientation(run, image, theirs, file);
            }
            WaysTest.pictures(run, file, new Stills.Image(shot.extension().equals("cur") ? "ico" : shot.extension(), "hosted", null), Arrays
                    .stream(Ways.Way.values()).filter(way -> way != Ways.Way.FILE
                            // a box that ends where the file does has no end in a source that does not say its length, and Smalt says so
                            && !(way.id().endsWith("no-length") && shot.name().matches(".*(metasize0|size_zero)\\.\\w+"))).toList());
            strip(run, file, image, directory);
            Skip.when(unjudged.isPresent(), "input:no-judge", unjudged.orElse(""));
        } finally {
            try (var files = Files.walk(directory)) {
                for (var left : files.sorted(Comparator.reverseOrder()).toList()) {
                    try {
                        Files.delete(left);
                    } catch (java.nio.file.FileSystemException held) {
                        // a tool that refused its file may still end: the next build clears the folder
                        run.measure("left", held.toString());
                    }
                }
            }
        }
    }

    /**
     * What another decoder shows.
     *
     * @param pixels its pixels, or nothing
     * @param planes its planes as they are coded, or nothing
     * @param peak how far a pixel may be off
     */
    private record Seen(Pixmap pixels, byte[] planes, double peak) {
    }

    private static List<Seen> outside(CaseRun run, Shot shot, Path file, Path directory) throws Exception {
        var reference = references(shot);
        if (!reference.isEmpty()) {
            return reference;
        }
        var data = Files.readAllBytes(file);
        var format = Images.detect(data).map(ImageFormat::name).orElse("");
        switch (format) {
            case "WEBP" -> {
                if (new String(data, 0, Math.min(data.length, 64), StandardCharsets.ISO_8859_1).contains("ANIM")) {
                    try (var reader = Images.openAnimation(MediaSource.of(data))) {
                        var size = reader.width() * reader.height();
                        var frames = WebpFrames.decode(run, file, false);
                        var seen = new ArrayList<Seen>();
                        for (var at = 0; at < frames.length; at += 4 * size) {
                            seen.add(new Seen(Pixmap.raw(reader.width(), frames, at, size, false), null, 0));
                        }
                        return seen;
                    }
                }
                if (!lossless(data)) {
                    // the planes say what was coded, whatever makes pixels of them, and the alpha comes with the pixels
                    return List.of(new Seen(null, run.judge(Oracle.Tool.DWEBP, "-quiet", file.toString(), "-yuv", "-o", "-"), 0),
                            new Seen(pam(run, file), null, 0));
                }
                return List.of(new Seen(pam(run, file), null, 0));
            }
            case "AVIF" -> {
                var target = directory.resolve("planes.y4m");
                var seen = new ArrayList<Seen>();
                try {
                    run.ask(Oracle.Tool.AVIFDEC, "--no-strict", file.toString(), target.toString());
                    seen.add(planes(target));
                    cropped(run, file, target).ifPresent(seen::add);
                } catch (IllegalStateException | AssertionError refused) {
                    run.measure("avifdec.refused", String.valueOf(refused.getMessage()).strip());
                }
                // avifdec writes planes that are neither cut nor turned, and libheif pixels that are
                seen.addAll(libheif(run, file, directory));
                return seen;
            }
            case "HEIC" -> {
                // ffmpeg writes the planes that are coded, of a picture that is not derived
                var seen = new ArrayList<Seen>();
                try {
                    seen.add(new Seen(null, run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-noautorotate", "-i", file.toString(),
                            "-frames:v", "1", "-f", "rawvideo", "-"), 0));
                } catch (IllegalStateException | AssertionError refused) {
                    run.measure("ffmpeg.refused", String.valueOf(refused.getMessage()).strip());
                }
                try {
                    seen.add(new Seen(null, tiles(run, file).orElseGet(() -> {
                        try {
                            return item(run, file, directory);
                        } catch (IllegalStateException failure) {
                            throw failure;
                        } catch (Exception failure) {
                            throw new IllegalStateException(failure);
                        }
                    }), 0));
                } catch (IllegalStateException | AssertionError refused) {
                    run.measure("item.refused", String.valueOf(refused.getMessage()).strip());
                }
                seen.addAll(libheif(run, file, directory));
                return seen;
            }
            case "JXL" -> {
                var target = directory.resolve("decoded.png");
                run.ask(Oracle.Tool.DJXL, file.toString(), target.toString());
                // the criterion of the conformance suite for its level 10
                return pixels(run, target, 0.004);
            }
            case "JPEG" -> {
                var target = directory.resolve("decoded.ppm");
                try {
                    run.ask(Oracle.Tool.DJPEG, "-outfile", target.toString(), file.toString());
                } catch (IllegalStateException refused) {
                    if (!Files.exists(target) || Files.size(target) == 0) {
                        return magick(run, file);
                    }
                }
                // one step for each of the two roundings of a transform and a color conversion
                return pixels(run, target, 2.0 / 255);
            }
            case "PNG" -> {
                var text = new String(data, StandardCharsets.ISO_8859_1);
                var control = text.indexOf("fcTL");
                if (text.contains("acTL") && (control < 0 || control > text.indexOf("IDAT"))) {
                    // a picture that is no frame of its animation, for readers without animations: libpng is one
                    var size = new String(run.judge(Oracle.Tool.PNGDUMP, "info", file.toString()), StandardCharsets.UTF_8)
                            .split("\\s+");
                    var raw = run.judge(Oracle.Tool.PNGDUMP, "pixels", file.toString());
                    var count = Integer.parseInt(size[1]) * Integer.parseInt(size[2]);
                    return List.of(new Seen(Pixmap.raw(Integer.parseInt(size[1]), raw, 0, count, raw.length == 8 * count), null,
                            0));
                }
                return pixels(run, file, 0);
            }
            case "BMP" -> {
                var drawn = drawn(run, shot, directory);
                return drawn.isEmpty() ? magick(run, file) : drawn;
            }
            case "TIFF" -> {
                // each of these reads some color models wrong, or not at all
                var seen = new ArrayList<Seen>();
                var target = directory.resolve("rgba.tif");
                for (var judge : List.<java.util.concurrent.Callable<List<Seen>>>of(() -> magick(run, file), () -> pixels(run, file,
                        0), () -> {
                    Oracle.run(Oracle.Tool.TIFF2RGBA, java.time.Duration.ofMinutes(1), List.of(file.toString(), target.toString()));
                    return pixels(run, target, 0);
                })) {
                    try {
                        seen.addAll(judge.call().subList(0, 1));
                    } catch (IllegalStateException | AssertionError refused) {
                        run.measure("refused." + seen.size(), String.valueOf(refused.getMessage()).strip());
                    }
                }
                return seen;
            }
            case "ICO" -> {
                // of the pictures of an icon the largest one is shown
                var sizes = new String(run.judge(Oracle.Tool.MAGICK, "identify", "-format", "%w %h\\n", file.toString()),
                        StandardCharsets.UTF_8).strip().lines().map(line -> line.split(" ")).mapToInt(size -> Integer.parseInt(size[0])
                        * Integer.parseInt(size[1])).toArray();
                var largest = IntStream.range(0, sizes.length).filter(index -> sizes[index] == Arrays.stream(sizes).max().orElse(0))
                        .toArray();
                var seen = new ArrayList<Seen>();
                for (var index : largest) {
                    seen.addAll(magick(run, file, index));
                }
                return seen;
            }
            default -> {
                return pixels(run, file, 0);
            }
        }
    }

    /** {@return the pictures of which the page of the BMP suite says that a file looks like one of them} */
    private static List<Seen> drawn(CaseRun run, Shot shot, Path directory) throws Exception {
        var name = shot.member().replaceFirst(".*/([gqbx]/[^/]+\\.bmp)$", "$1");
        var seen = new ArrayList<Seen>();
        if (!shot.vector().startsWith("bmpsuite") || name.equals(shot.member())) {
            return seen;
        }
        var folder = shot.member().substring(0, shot.member().length() - name.length()) + "html/";
        try (var zip = new ZipFile(Conformance.vector(shot.vector()).toFile())) {
            var page = new String(zip.getInputStream(zip.getEntry(folder + "bmpsuite.html")).readAllBytes(), StandardCharsets
                    .ISO_8859_1);
            var at = page.indexOf(name + "</td>");
            if (at < 0) {
                return seen;
            }
            var matcher = Pattern.compile("src=\"([^\"/]+\\.png)\"").matcher(page.substring(at, page.indexOf("src=\"../", at)));
            while (matcher.find()) {
                seen.addAll(pixels(run, Files.write(directory.resolve("drawn.png"), zip.getInputStream(zip.getEntry(folder
                        + matcher.group(1))).readAllBytes()), 0));
            }
        }
        return seen;
    }

    private static final Pattern CROP = Pattern.compile("derived crop rect: X: (\\d+), Y: (\\d+), W: (\\d+), H: (\\d+)");

    /** {@return the piece of the planes that a file shows, which avifdec names and does not cut out} */
    private static java.util.Optional<Seen> cropped(CaseRun run, Path file, Path planes) throws Exception {
        var info = CROP.matcher(new String(run.judge(Oracle.Tool.AVIFDEC, "--no-strict", "--info", file.toString()), StandardCharsets
                .UTF_8));
        if (!info.find()) {
            return java.util.Optional.empty();
        }
        // a cut through a sample of color needs pixels first: then only the light can be compared, and the other judges remain
        var crop = "crop=" + info.group(3) + ":" + info.group(4) + ":" + info.group(1) + ":" + info.group(2) + ":exact=1";
        return java.util.Optional.of(new Seen(null, run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", planes.toString(), "-vf", crop
                + ",extractplanes=y", "-f", "rawvideo", "-"), 0));
    }

    /** {@return the planes of a picture of tiles, which ffmpeg decodes and puts where the file says, or nothing for another} */
    private static java.util.Optional<byte[]> tiles(CaseRun run, Path file) throws Exception {
        var groups = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-show_stream_groups", "-show_streams", "-of",
                "json", file.toString()), "stream_groups");
        Object grid = null;
        for (var group : groups) {
            // the tiles of the picture that the file names as its own come before those of another, as a thumbnail or a gain map
            if ("Tile Grid".equals(Json.at(group, "type")) && (grid == null || "1".equals(String.valueOf(Json.at(group, "disposition",
                    "default"))))) {
                grid = group;
            }
        }
        if (grid == null) {
            return java.util.Optional.empty();
        }
        var component = Json.list(grid, "components").getFirst();
        var inputs = new StringBuilder();
        var layout = new StringBuilder();
        var tiles = Json.list(component, "subcomponents");
        for (var tile : tiles) {
            inputs.append("[0:").append(Json.at(tile, "stream_index")).append(']');
            layout.append(layout.isEmpty() ? "" : "|").append(Json.at(tile, "tile_horizontal_offset")).append('_').append(Json.at(tile,
                    "tile_vertical_offset"));
        }
        return java.util.Optional.of(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-noautorotate", "-i", file.toString(),
                "-filter_complex", inputs + (tiles.size() == 1 ? "" : "xstack=inputs=" + tiles.size() + ":layout=" + layout + ",") + "crop=" + Json.at(component,
                "width") + ":" + Json.at(component, "height") + ":" + Json.at(component, "horizontal_offset") + ":" + Json.at(component,
                "vertical_offset") + ":exact=1", "-frames:v", "1", "-f", "rawvideo", "-"));
    }

    /** {@return the planes of the only coded picture of a HEIF file, which MP4Box takes out and ffmpeg decodes} */
    private static byte[] item(CaseRun run, Path file, Path directory) throws Exception {
        var result = run.ask(Oracle.Tool.MP4BOX, "-info", file.toString());
        var info = new String(result.stdout(), StandardCharsets.UTF_8) + result.stderr();
        var primary = Pattern.compile("Primary Item - ID (\\d+)").matcher(info);
        if (!primary.find()) {
            throw new IllegalStateException("the file names no picture");
        }
        var item = primary.group(1);
        if (!info.contains("ID " + item + " type hvc1")) {
            // a picture may be another one under a second number ("iden"), turned or cut at most
            var boxes = new String(run.judge(Oracle.Tool.HEIF_INFO, "-d", file.toString()), StandardCharsets.UTF_8);
            while (Pattern.compile("item_ID: " + item + "\\s[^-]*?item_type: iden").matcher(boxes).find()) {
                var source = Pattern.compile("reference with type 'dimg' from ID: " + item + " to IDs: (\\d+) *\\R").matcher(boxes);
                if (!source.find()) {
                    break;
                }
                item = source.group(1);
            }
            if (!info.contains("ID " + item + " type hvc1") || item.equals(primary.group(1))) {
                throw new IllegalStateException("the picture is derived from others");
            }
        }
        var stream = directory.resolve("item.265");
        // it says nothing where all went well
        Oracle.execute(Oracle.Tool.MP4BOX, java.time.Duration.ofMinutes(1), null, List.of("-dump-item", item + ":path=" + Path.of("").toAbsolutePath().relativize(stream
                .toAbsolutePath()).toString().replace('\\', '/'), file.toString()));
        if (!Files.exists(stream)) {
            throw new IllegalStateException("MP4Box took no item out");
        }
        return run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-f", "hevc", "-i", stream.toString(), "-frames:v", "1", "-f", "rawvideo",
                "-");
    }

    private static List<Seen> libheif(CaseRun run, Path file, Path directory) throws Exception {
        var picture = directory.resolve("picture.png");
        try {
            run.ask(Oracle.Tool.HEIF_DEC, "--disable-limits", file.toString(), picture.toString());
        } catch (IllegalStateException | AssertionError refused) {
            run.measure("libheif.refused", String.valueOf(refused.getMessage()).strip());
            return List.of();
        }
        if (Files.exists(picture)) {
            return pixels(run, picture, COLOR);
        }
        // it writes every picture of the file, numbered as heif-info lists them: the primary one is the one to show
        var listed = new String(run.judge(Oracle.Tool.HEIF_INFO, file.toString()), StandardCharsets.UTF_8).lines().filter(line ->
                line.startsWith("image: ")).toList();
        var number = 1 + IntStream.range(0, listed.size()).filter(index -> listed.get(index).contains("primary")).findFirst()
                .orElse(0);
        return pixels(run, directory.resolve("picture-" + number + ".png"), COLOR);
    }

    private static boolean lossless(byte[] webp) {
        for (var at = 12; at + 8 <= webp.length; ) {
            if (new String(webp, at, 4, StandardCharsets.ISO_8859_1).equals("VP8L")) {
                return true;
            }
            var size = java.nio.ByteBuffer.wrap(webp, at + 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
            at = size < 0 ? webp.length : at + 8 + size + (size & 1);
        }
        return false;
    }

    private static List<Seen> magick(CaseRun run, Path file) throws Exception {
        return magick(run, file, 0);
    }

    private static List<Seen> magick(CaseRun run, Path file, int index) throws Exception {
        var first = file + "[" + index + "]";
        var size = new String(run.judge(Oracle.Tool.MAGICK, "identify", "-format", "%w %h %z", first), StandardCharsets.UTF_8)
                .strip().split(" ");
        var deep = Integer.parseInt(size[2]) > 8;
        var raw = run.judge(Oracle.Tool.MAGICK, first, "-colorspace", "sRGB", "-depth", deep ? "16" : "8", "-endian", "LSB", "rgba:-");
        return List.of(new Seen(Pixmap.raw(Integer.parseInt(size[0]), raw, 0, Integer.parseInt(size[0]) * Integer.parseInt(size[1]),
                deep), null, 0));
    }

    private static Pixmap pam(CaseRun run, Path file) throws IOException {
        var pam = run.judge(Oracle.Tool.DWEBP, "-quiet", file.toString(), "-pam", "-o", "-");
        var header = new String(pam, 0, Math.min(pam.length, 200), StandardCharsets.ISO_8859_1);
        var start = header.indexOf("ENDHDR\n") + 7;
        return Pixmap.raw(Integer.parseInt(header.replaceFirst("(?s).*WIDTH (\\d+).*", "$1")), pam, start, (pam.length - start) / 4,
                false);
    }

    /** Reads the pictures of a file with ffmpeg, which shows lossless formats to the bit. */
    private static List<Seen> pixels(CaseRun run, Path file, double peak) throws Exception {
        var size = new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", "v:0", "-show_entries",
                "stream=width,height,pix_fmt", "-of", "csv=p=0", file.toString()), StandardCharsets.UTF_8).strip().split(",");
        var deep = size[2].matches(".*(16|48|64|10|12)(le|be)");
        var raw = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-noautorotate", "-i", file.toString(), "-map", "0:v:0",
                "-fps_mode", "passthrough", "-pix_fmt", deep ? "rgba64le" : "rgba", "-f", "rawvideo", "-");
        var pixels = Integer.parseInt(size[0]) * Integer.parseInt(size[1]);
        var seen = new ArrayList<Seen>();
        for (var at = 0L; at < raw.length; at += (deep ? 8L : 4L) * pixels) {
            seen.add(new Seen(Pixmap.raw(Integer.parseInt(size[0]), raw, (int) at, pixels, deep), null, peak));
        }
        return seen;
    }

    private static Seen planes(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        var at = 0;
        // one line for the file and one for its picture
        for (var lines = 0; lines < 2; at++) {
            lines += data[at] == '\n' ? 1 : 0;
        }
        return new Seen(null, Arrays.copyOfRange(data, at, data.length), 0);
    }

    /** {@return the pictures that a set brings itself} */
    private static List<Seen> references(Shot shot) throws IOException {
        if (!shot.vector().startsWith("gif-pygif-")) {
            return List.of();
        }
        var config = shot.vector().replaceFirst("\\.gif$", ".conf");
        if (!Conformance.listed(config)) {
            return List.of();
        }
        var text = Files.readString(Conformance.vector(config));
        var width = Integer.parseInt(text.replaceFirst("(?s).*?\nwidth = (\\d+).*", "$1"));
        var seen = new ArrayList<Seen>();
        var matcher = Pattern.compile("(?m)^pixels = (\\S+)$").matcher(text);
        while (matcher.find()) {
            var raw = Files.readAllBytes(Conformance.vector("gif-pygif-" + matcher.group(1)));
            seen.add(new Seen(Pixmap.raw(width, raw, 0, raw.length / 4, false), null, 0));
        }
        return seen;
    }

    private static java.util.Optional<String> wrong(DecodedImage image, Seen seen) {
        try {
            return Pixmap.of(image.picture()).wrong(seen.pixels(), 10.0 / 255, 3.0 / 255);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void compare(CaseRun run, Shot shot, DecodedImage image, List<Seen> theirs, Path file) throws Exception {
        var first = theirs.getFirst();
        if (image.format() == ImageFormat.WEBP && first.planes() != null) {
            var alpha = Pixmap.of(image.picture()).samples();
            var wrong = IntStream.range(0, alpha.length / 4).filter(pixel -> alpha[4 * pixel + 3] != theirs.getLast().pixels()
                    .samples()[4 * pixel + 3]).findFirst();
            run.expect("judge.alpha", wrong.isEmpty(), "another alpha from pixel " + wrong.orElse(-1) + " on");
            run.expect("judge.planes", Arrays.equals(Film.planes(image.picture()), Arrays.copyOf(first.planes(), Film
                    .planes(image.picture()).length)), "other planes: "
                    + PictureDump.picture(image.picture()));
            return;
        }
        if (shot.vector().startsWith("bmpsuite") && image.iccProfile().isPresent()) {
            // the suite shows what the profile makes of the samples, and the matrix of one that swaps two colors is a rough one
            var converted = Images.decode(file, DEEP.toBuilder().convertToSrgb(true).build());
            var off = theirs.stream().allMatch(seen -> wrong(converted, seen).isPresent() && wrong(image, seen).isPresent());
            run.expect("judge.pixels", !off, "neither the samples nor what the profile makes of them: " + wrong(converted, first)
                    .orElse(""));
            return;
        }
        if (shot.vector().startsWith("bmpsuite")) {
            var said = new ArrayList<String>();
            for (var seen : theirs) {
                // a sample of more bits than the suite's picture has rounds to it, from up to one step of 11 bits beside it
                said.add(Pixmap.of(image.picture()).wrong(seen.pixels(), 0.5 / 255 + 1.0 / 2047, 0.51 / 255).orElse(""));
            }
            run.expect("judge.pixels", said.contains(""), "none of the pictures of the suite: " + said);
            return;
        }
        if ((theirs.stream().anyMatch(seen -> seen.planes() != null) || image.format() == ImageFormat.TIFF || image.format()
                == ImageFormat.ICO) && theirs.size() > 1) {
            // each of these judges reads some files wrong or not at all: one has to show the same
            var said = new ArrayList<String>();
            for (var seen : theirs) {
                // libheif turns its pixels, and the judges of TIFF do not
                said.add(seen.planes() == null ? Pixmap.of(image.format() == ImageFormat.TIFF || image.format() == ImageFormat
                        .ICO ? image.picture() : ImageOps.orient(
                        image.picture(), image.orientation())).wrong(seen.pixels(), seen.peak(), seen.peak() / 2)
                        .orElse("") : image.picture() instanceof YuvPicture || image.picture() instanceof Yuv16Picture ? same(image,
                        seen.planes()) : "no planes");
            }
            run.measure("judges", said);
            run.expect("judge.any", said.contains(""), PictureDump.picture(image.picture()) + ": " + said);
            return;
        }
        if (first.planes() != null) {
            if (image.picture() instanceof YuvPicture || image.picture() instanceof Yuv16Picture) {
                var ours = new ByteArrayOutputStream();
                ours.writeBytes(Film.planes(image.picture()));
                var at = Arrays.mismatch(ours.toByteArray(), 0, Math.min(ours.size(), first.planes().length), first.planes(), 0, Math
                        .min(ours.size(), first.planes().length));
                run.expect("judge.planes", at < 0 && ours.size() <= first.planes().length, PictureDump.picture(image.picture())
                        + ": " + ours.size() + " bytes of planes, the judge has " + first.planes().length + ", the first other one is "
                        + at);
            } else {
                run.expect("judge.planes", false, "pixels of " + image.picture().getClass().getSimpleName() + ", not planes");
            }
            return;
        }
        // djxl turns a picture as its file says
        var ours = Pixmap.of(image.format() == ImageFormat.JXL ? ImageOps.orient(image.picture(), image.orientation()) : image
                .picture());
        var wrong = ours.wrong(first.pixels(), first.peak(), first.peak() / 2);
        run.measure("judge.error", ours.error(first.pixels()));
        if (wrong.isEmpty()) {
            // two roundings go up as often as down: a picture that is a little brighter or redder all over is another one, though no
            // sample is far off
            var bias = ours.bias(first.pixels());
            // the tools of JPEG XL and libheif write 8 bits of a deeper picture, and may cut off where others round
            var cut = image.format() == ImageFormat.JXL ? 0.3 : List.of(ImageFormat.AVIF, ImageFormat.HEIC).contains(image.format()) ? 0.15 : 0.02;
            run.expect("judge.bias", bias <= cut + 0.5 / Math.sqrt(ours.width() * ours.height()), "a channel is off by " + bias
                    + " of 255 in the mean over the whole picture");
        }
        if (image.format() == ImageFormat.JXL && wrong.isPresent() && theirs.size() == 1) {
            // djxl has no way to the profile of the file, and gives linear light instead: both can be asked for sRGB
            var target = file.resolveSibling("srgb.png");
            run.ask(Oracle.Tool.DJXL, "--color_space=RGB_D65_SRG_Rel_SRG", file.toString(), target.toString());
            var converted = Images.decode(file, DEEP.toBuilder().convertToSrgb(true).build());
            wrong = Pixmap.of(ImageOps.orient(converted.picture(), converted.orientation())).wrong(pixels(run, target, 0).getFirst().pixels(), 3.01 / 255, 1.0 / 255);
        }
        if (shot.vector().startsWith("gif-pygif-") && (shown(file) > theirs.size() || shown(file) == theirs.size() && wrong.isPresent())) {
            // the suite puts images without a time between them into one picture, and Smalt gives each as a frame of its own
            pygif(run, file, theirs);
            return;
        }
        if (wrong.isPresent() && List.of(ImageFormat.HEIC, ImageFormat.AVIF).contains(image.format()) && first.peak() == COLOR) {
            // where libheif alone reads the file there are only its pixels, and it stretches the color of four pixels in its own way: then
            // the mean of each channel has to be the same to a tenth of a step
            wrong = ours.wrong(first.pixels(), 48.0 / 255, 2.0 / 255);
            run.expect("judge.bias", ours.bias(first.pixels()) <= 0.1, "a channel is off by " + ours.bias(first.pixels())
                    + " of 255 in the mean over the whole picture");
        }
        if (image.format() == ImageFormat.JXL && wrong.isPresent() && associated(ours).wrong(first.pixels(), 1.5 / 255, 1.0 / 255).isEmpty()) {
            // djxl writes colors that are multiplied by their alpha as they are, and Smalt divides them, as its documentation says
            run.measure("judge.associated", "the colors multiplied by their alpha are djxl's");
            wrong = java.util.Optional.empty();
        }
        if (wrong.isPresent() && List.of(ImageFormat.PNG, ImageFormat.GIF, ImageFormat.JPEG).contains(image.format())) {
            // ffmpeg does not read the transparent gray of some depths: then a second tool decides between the two, on the alpha alone where it
            // turns the colors by the gamma of the file
            var second = magick(run, file).getFirst().pixels();
            if (ours.wrong(second, 0, 0).isEmpty() || second.deepest() == first.pixels().deepest() && second.samples().length == first.pixels()
                    .samples().length && ours.wrong(clear(first.pixels(), second), first.peak(), first.peak() / 2).isEmpty()) {
                run.measure("judge.second", "ImageMagick shows what Smalt shows, and the first judge not: " + wrong.get());
                wrong = java.util.Optional.empty();
            }
        }
        run.expect("judge.pixels", wrong.isEmpty(), wrong.orElse(""));
        if (theirs.size() > 1) {
            try (var reader = Images.openAnimation(MediaSource.of(file))) {
                var shown = 0;
                for (var frame = reader.read(); frame != null; frame = reader.read(), shown++) {
                    if (shown < theirs.size()) {
                        var seen = theirs.get(shown);
                        var other = Pixmap.of(frame.picture()).wrong(seen.pixels(), seen.peak(), seen.peak() / 2);
                        run.expect("judge.frames", other.isEmpty(), "frame " + shown + ": " + other.orElse(""));
                    }
                }
                run.expect("judge.count", shown == theirs.size(), shown + " frames, not " + theirs.size());
            }
        }
    }

    /** Gives the colors of one picture the alpha of another. */
    private static Pixmap clear(Pixmap colors, Pixmap alpha) {
        var samples = colors.samples().clone();
        for (var at = 3; at < samples.length; at += 4) {
            samples[at] = alpha.samples()[at];
        }
        return new Pixmap(colors.width(), colors.height(), colors.deepest(), samples);
    }

    private static Pixmap associated(Pixmap picture) {
        var samples = picture.samples().clone();
        for (var at = 0; at < samples.length; at++) {
            samples[at] = at % 4 == 3 ? samples[at] : (int) Math.round((double) samples[at] * samples[at | 3] / picture.deepest());
        }
        return new Pixmap(picture.width(), picture.height(), picture.deepest(), samples);
    }

    private static int shown(Path file) throws Exception {
        try (var reader = Images.openAnimation(MediaSource.of(file))) {
            var frames = 0;
            while (reader.read() != null) {
                frames++;
            }
            return frames;
        }
    }

    /** States that the pictures of the suite are frames of a GIF in their order, and that its last one ends the file. */
    private static void pygif(CaseRun run, Path file, List<Seen> theirs) throws Exception {
        var found = 0;
        var last = false;
        try (var reader = Images.openAnimation(MediaSource.of(file))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                var picture = Pixmap.of(frame.picture());
                last = picture.wrong(theirs.getLast().pixels(), 0, 0).isEmpty();
                if (found < theirs.size() && picture.wrong(theirs.get(found).pixels(), 0, 0).isEmpty()) {
                    found++;
                }
            }
        }
        run.expect("judge.pixels", found == theirs.size() && last, "only " + found + " of the " + theirs.size() + " pictures of the suite are among the frames, "
                + "and the last frame is " + (last ? "" : "not ") + "the last of them");
    }

    /** {@return whether the light is a piece of a larger picture of 8 bits, which a file of a cut picture holds whole} */
    private static boolean cut(DecodedImage image, byte[] planes) {
        if (!(image.picture() instanceof YuvPicture yuv) || image.picture().width() < 32 || planes.length <= yuv.width() * yuv.height() * 3 / 2) {
            return false;
        }
        // the width of the larger one is not known here: the distance of two rows that follow each other in the piece tells it
        var row = Arrays.copyOfRange(yuv.y(), 0, yuv.width());
        var next = Arrays.copyOfRange(yuv.y(), yuv.yStride(), yuv.yStride() + yuv.width());
        for (var at = index(planes, row, 0); at >= 0; at = index(planes, row, at + 1)) {
            for (var width = index(planes, next, at + yuv.width()) - at; width > 0 && width <= 8192; width = index(planes, next, at + width + 1) - at) {
                var same = true;
                for (var y = 0; same && y < yuv.height(); y++) {
                    same = at + y * width + yuv.width() <= planes.length && Arrays.equals(planes, at + y * width, at + y * width + yuv.width(), yuv
                            .y(), y * yuv.yStride(), y * yuv.yStride() + yuv.width());
                }
                if (same) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int index(byte[] bytes, byte[] part, int from) {
        for (var at = from; at + part.length <= bytes.length; at++) {
            if (bytes[at] == part[0] && Arrays.equals(bytes, at, at + part.length, part, 0, part.length)) {
                return at;
            }
        }
        return -1;
    }

    /** Compares planes, or the light alone where the judge gives no more. */
    private static String same(DecodedImage image, byte[] planes) {
        var ours = Film.planes(image.picture());
        var light = image.picture().width() * image.picture().height() * (image.picture().bitDepth() > 8 ? 2 : 1);
        if (planes.length == light && planes.length < ours.length) {
            ours = Arrays.copyOf(ours, light);
        }
        return Arrays.equals(ours, planes) || cut(image, planes) ? "" : "other planes";
    }

    /** States that the picture is turned and mirrored as its file says, which the pixels of Smalt leave to their user. */
    private static void orientation(CaseRun run, DecodedImage image, List<Seen> theirs, Path file) throws Exception {
        if (image.format() == ImageFormat.HEIC || image.format() == ImageFormat.AVIF) {
            var turned = theirs.stream().map(Seen::pixels).filter(java.util.Objects::nonNull).findFirst();
            if (turned.isEmpty()) {
                run.measure("orientation", "nobody turns the picture");
                return;
            }
            // whatever the two make of the colors, the right way to turn it comes nearest
            var least = Double.POSITIVE_INFINITY;
            var ours = Double.POSITIVE_INFINITY;
            var best = image.orientation();
            for (var orientation : Orientation.values()) {
                var error = Pixmap.of(ImageOps.orient(image.picture(), orientation)).distance(turned.get());
                ours = orientation == image.orientation() ? error : ours;
                if (error < least) {
                    least = error;
                    best = orientation;
                }
            }
            if (Double.isInfinite(least)) {
                run.measure("orientation", "libheif shows another picture of the file");
                return;
            }
            run.expect("orientation", ours <= least + 1e-9, image.orientation() + ", and libheif shows "
                    + best + ": " + ours + " against " + least);
        } else if (image.format() == ImageFormat.JPEG || image.format() == ImageFormat.TIFF || image.format() == ImageFormat.PNG
                || image.format() == ImageFormat.WEBP) {
            var codes = ExifTool.list(run, List.of(file), "-IFD0:Orientation").get(file);
            var said = codes == null ? List.<String>of() : codes.stream().filter(tag -> tag.name().equals("Orientation")).map(
                    ExifTool.Tag::value).toList();
            // a value that the format does not know means no turn
            var expected = said.isEmpty() || !said.getFirst().matches("[1-8]") ? "1" : said.getFirst();
            run.expect("orientation", expected.equals(String.valueOf(image.orientation().exifCode())), image.orientation()
                    + ", ExifTool reads " + expected);
        }
    }

    /** States that nothing stays of what a camera keeps beside the picture, and without its place at least not the country. */
    static void camera(CaseRun run, String rule, byte[] file, byte[] stripped, boolean all) {
        var regions = Beside.of(file);
        if (regions.isEmpty()) {
            return;
        }
        run.measure("beside", regions.stream().map(Beside::name).distinct().toList());
        if (all) {
            var left = Beside.left(file, regions, stripped);
            run.expect(rule + ".camera", left.isEmpty(), "data beside the picture is still there: " + left);
        } else {
            // the code of the country in whose network the phone was, under which Samsung writes its digits
            var country = new String(stripped, java.nio.charset.StandardCharsets.ISO_8859_1);
            var at = country.indexOf("MCC_Data");
            run.expect(rule + ".country", at < 0, "the country of the phone is still there: " + (at < 0 ? "" : country.substring(at, Math.min(
                    country.length(), at + 11))));
        }
    }

    private static void strip(CaseRun run, Path file, DecodedImage image, Path directory) throws Exception {
        for (var all : new boolean[]{false, true}) {
            var rule = all ? "strip-all" : "strip-location";
            byte[] stripped;
            try {
                stripped = all ? ImageMetadataEditor.stripAll(Files.readAllBytes(file)) : ImageMetadataEditor.stripLocation(Files
                        .readAllBytes(file));
            } catch (MediaException refused) {
                run.measure(rule + ".refused", refused.toString());
                continue;
            }
            camera(run, rule, Files.readAllBytes(file), stripped, all);
            var target = Files.write(directory.resolve(rule + file.getFileName()), stripped);
            try {
                var left = Images.decode(target, DEEP);
                run.expect(rule + ".pixels", PictureDump.picture(left.picture()).equals(PictureDump.picture(image.picture())),
                        PictureDump.picture(left.picture()) + ", not " + PictureDump.picture(image.picture()));
                run.expect(rule + ".orientation", left.orientation() == image.orientation(), left.orientation() + ", not " + image
                        .orientation());
            } catch (MediaException refused) {
                run.expect(rule + ".opens", false, "the picture is refused without its metadata: " + refused);
            }
        }
    }
}

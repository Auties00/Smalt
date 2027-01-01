package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;

/**
 * The metadata that must survive reading a picture and writing it in another format, with the pictures that carry it and
 * ExifTool's reading of the two files. A format that has no field for a value is a listed difference, not a silence: the
 * rule {@code survives.<field>} breaks for it.
 */
public final class Survival {
    /** The density of the sources, different in the two directions so that swapped axes show. */
    private static final int ACROSS = 300;

    private static final int DOWN = 150;

    /** Tags as any editor writes them, those of the first directory and of the Exif directory apart. */
    private static final List<String> PLAIN = List.of("-IFD0:Artist=An artist", "-IFD0:Make=A maker",
            "-IFD0:ImageDescription=A description", "-IFD0:Copyright=A right");

    private static final List<String> FULL = List.of("-ExifIFD:ExposureTime=0.008", "-ExifIFD:LensModel=A lens",
            "-GPS:GPSLatitude=47.5", "-GPS:GPSLatitudeRef=N", "-XMP-dc:Creator=A creator", "-IFD0:Orientation#=6");

    private Survival() {
        throw new AssertionError();
    }

    /**
     * One source.
     *
     * @param name the name
     * @param format the format of the file
     * @param recipe makes the file
     */
    public record Source(String name, String format, Recipe recipe) {
    }

    /** {@return the sources} */
    public static List<Source> sources() {
        var profile = Recipe.hosted("skia-image-gradient_displayp3.jpeg");
        var deep = Recipe.ffmpeg("png", "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=1", "-frames:v", "1", "-pix_fmt",
                "rgb48be");
        return List.of(
                new Source("tiff-with-exif", "tiff", tagged(RichImages.plain("tiff"), "tiff", profile, true)),
                new Source("tiff-without-exif-directory", "tiff", tagged(RichImages.plain("tiff"), "tiff", profile,
                        false)),
                new Source("jpeg-with-exif", "jpeg", tagged(RichImages.plain("jpeg"), "jpg", profile, true)),
                new Source("webp-with-exif", "webp", tagged(RichImages.plain("webp"), "webp", profile, true)),
                new Source("png-with-exif", "png", tagged(RichImages.plain("png"), "png", profile, true)),
                new Source("png-16-bit", "png", tagged(deep, "png", profile, false)));
    }

    private static Recipe tagged(Recipe picture, String extension, Recipe profile, boolean full) {
        return Recipe.java("tagged picture " + extension + " " + full + PLAIN + FULL, extension, List.of(picture,
                profile), (inputs, output) -> {
            Files.delete(output);
            var arguments = new ArrayList<>(PLAIN);
            if (full) {
                arguments.addAll(FULL);
            }
            switch (extension) {
                case "png" -> arguments.addAll(List.of("-PNG-pHYs:PixelsPerUnitX=" + perMetre(ACROSS),
                        "-PNG-pHYs:PixelsPerUnitY=" + perMetre(DOWN), "-PNG-pHYs:PixelUnits#=1"));
                case "jpg" -> arguments.addAll(List.of("-JFIF:XResolution=" + ACROSS, "-JFIF:YResolution=" + DOWN,
                        "-JFIF:ResolutionUnit#=1"));
                default -> {
                }
            }
            arguments.addAll(List.of("-IFD0:XResolution=" + ACROSS, "-IFD0:YResolution=" + DOWN,
                    "-IFD0:ResolutionUnit#=2", "-tagsFromFile", inputs.get(1).toString(), "-ICC_Profile", "-o",
                    output.toString(), inputs.getFirst().toString()));
            Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), arguments);
        });
    }

    private static long perMetre(int perInch) {
        return Math.round(perInch / 0.0254);
    }

    /**
     * States which fields of a source its copy still has.
     *
     * @param run the run
     * @param source the source
     * @param target the copy
     * @return the fields that were lost
     */
    public static List<String> compare(CaseRun run, Path source, Path target) throws IOException {
        var contents = Contents.pictures(run, List.of(source, target));
        var before = contents.getFirst();
        var after = contents.getLast();
        var lost = new ArrayList<String>();
        for (var name : List.of("Artist", "Make", "ImageDescription", "Copyright", "ExposureTime", "LensModel",
                "GPSLatitude", "Creator", "Orientation")) {
            var values = before.tagNamed(name);
            // a writer may turn the picture, by its samples or by the rotation of a HEIF item, and say so
            if (name.equals("Orientation") && !values.isEmpty() && !after.tagNamed(name).contains(values.getFirst())
                    && (after.tagNamed("Rotation").stream().anyMatch(angle -> !angle.equals("0")) || turned(before,
                    after))) {
                continue;
            }
            if (!values.isEmpty()) {
                survives(run, name, after.tagNamed(name).contains(values.getFirst()), values.getFirst() + " became "
                        + after.tagNamed(name), lost);
            }
        }
        // ExifTool does not look into the codestream of JPEG XL, which has the profile and the depth: libjxl gives both
        var pixels = after;
        var profile = after;
        if (target.toString().endsWith(".jxl")) {
            var picture = target.resolveSibling("decoded.png");
            var original = target.resolveSibling("original.icc");
            Oracle.run(Oracle.Tool.DJXL, Duration.ofMinutes(1), List.of(target.toString(), picture.toString(),
                    "--orig_icc_out=" + original));
            pixels = Contents.pictures(run, List.of(picture)).getFirst();
            profile = Contents.profile(run, original);
            Files.delete(picture);
        }
        for (var column : List.of("RedMatrixColumn", "GreenMatrixColumn", "BlueMatrixColumn")) {
            var expected = before.tag("ICC_Profile:" + column);
            if (expected.isEmpty()) {
                throw new IllegalStateException("the source has no color profile");
            }
            var found = profile.tag("ICC_Profile:" + column);
            survives(run, "profile", !found.isEmpty() && near(expected.getFirst(), found.getFirst()), column + " "
                    + expected + " became " + found, lost);
        }
        var curves = curves(source);
        survives(run, "curves", !curves.isEmpty() && curves.equals(curves(profile.file())),
                "the transfer curves of the profile are not the same", lost);
        if (target.toString().endsWith(".jxl")) {
            Files.delete(profile.file());
        }
        // whole pixels per metre, as PNG and BMP store it, are off by at most half of one: 0.0127 dots per inch
        for (var axis : List.of("X", "Y")) {
            var expected = axis.equals("X") ? ACROSS : DOWN;
            var found = density(after, axis);
            survives(run, "density." + axis, found.isPresent() && Math.abs(found.getAsDouble() - expected) <= 0.0127,
                    expected + " dots per inch became " + (found.isPresent() ? found.getAsDouble() : "none"), lost);
        }
        if (depth(before) > 8) {
            survives(run, "depth", depth(pixels) > 8, depth(before) + " bits became " + depth(pixels), lost);
        }
        return lost;
    }

    /** The colorants of Display P3 under the white point of profiles (D50), as Apple's own profile has them. */
    private static final java.util.Map<String, String> DISPLAY_P3 = java.util.Map.of("rXYZ", "0.51512 0.24120 -0.00105",
            "gXYZ", "0.29198 0.69225 0.04189", "bXYZ", "0.15710 0.06657 0.78407", "wtpt",
            // the white point of every profile of version 4 (ICC.1:2022, 7.2.16)
            "0.9642 1.0 0.82491");

    /**
     * Says what is wrong with the color profile of a file that should be Display P3: its three colorants, and its curves,
     * which are those of sRGB (SMPTE EG 432-1 primaries, IEC 61966-2-1 transfer).
     *
     * @param file the file
     * @return what is wrong, or an empty string
     */
    public static String notDisplayP3(Path file) throws IOException {
        var entries = entries(profile(file));
        for (var colorant : DISPLAY_P3.entrySet()) {
            var data = entries.get(colorant.getKey());
            var values = data == null ? "nothing" : data.getInt(8) / 65536.0 + " " + data.getInt(12) / 65536.0 + " "
                    + data.getInt(16) / 65536.0;
            if (data == null || !near(colorant.getValue(), values)) {
                return colorant.getKey() + " is " + values;
            }
        }
        for (var curve : List.of("rTRC", "gTRC", "bTRC")) {
            for (var level : new double[]{0.02, 0.25, 0.5, 0.75}) {
                var expected = level <= 0.04045 ? level / 12.92 : Math.pow((level + 0.055) / 1.055, 2.4);
                var found = entries.containsKey(curve) ? value(entries.get(curve), level) : Double.NaN;
                // the tables of profiles have 1024 entries of 16 bits, which is finer than this
                if (!(Math.abs(found - expected) <= 0.002)) {
                    return curve + " gives " + found + " at " + level + ", not " + expected;
                }
            }
        }
        return "";
    }

    /** Returns what a curve makes of a level (ICC.1:2022, 10.6 and 10.18). */
    private static double value(java.nio.ByteBuffer curve, double level) {
        if (curve.getInt(0) == 0x63757276) {
            var count = curve.getInt(8);
            if (count < 2) {
                return count == 0 ? level : Math.pow(level, (curve.getShort(12) & 0xFFFF) / 256.0);
            }
            var at = level * (count - 1);
            var low = (int) at;
            var first = (curve.getShort(12 + 2 * low) & 0xFFFF) / 65535.0;
            var second = (curve.getShort(12 + 2 * Math.min(count - 1, low + 1)) & 0xFFFF) / 65535.0;
            return first + (second - first) * (at - low);
        }
        var kind = curve.getShort(8);
        if (curve.getInt(0) != 0x70617261 || kind < 3) {
            return kind == 0 ? Math.pow(level, curve.getInt(12) / 65536.0) : Double.NaN;
        }
        var p = new double[7];
        for (var i = 0; i < (kind == 3 ? 5 : 7); i++) {
            p[i] = curve.getInt(12 + 4 * i) / 65536.0;
        }
        return level >= p[4] ? Math.pow(p[1] * level + p[2], p[0]) + p[5] : p[3] * level + p[6];
    }

    private static byte[] profile(Path file) throws IOException {
        var answer = Oracle.execute(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), null, List.of("-b", "-ICC_Profile",
                file.toString())).stdout();
        // a file that is a profile itself has no tag that holds it
        return answer.length == 0 && file.toString().endsWith(".icc") ? Files.readAllBytes(file) : answer;
    }

    /** Returns the data of the tags of a color profile by their signatures. */
    private static java.util.Map<String, java.nio.ByteBuffer> entries(byte[] profile) {
        var entries = new java.util.TreeMap<String, java.nio.ByteBuffer>();
        if (profile.length < 132) {
            return entries;
        }
        var data = java.nio.ByteBuffer.wrap(profile);
        for (var i = 0; i < data.getInt(128); i++) {
            entries.put(new String(profile, 132 + 12 * i, 4, java.nio.charset.StandardCharsets.US_ASCII), data.slice(
                    data.getInt(136 + 12 * i), data.getInt(140 + 12 * i)));
        }
        return entries;
    }

    /** Returns the data of the three transfer curves of the color profile ExifTool takes out of a file. */
    private static List<String> curves(Path file) throws IOException {
        var curves = new ArrayList<String>();
        entries(profile(file)).forEach((name, data) -> {
            if (name.matches("[rgb]TRC")) {
                var bytes = new byte[data.remaining()];
                data.duplicate().get(bytes);
                curves.add(name + java.util.HexFormat.of().formatHex(bytes));
            }
        });
        return curves;
    }

    /** Returns whether the sides of the picture are swapped. */
    private static boolean turned(Contents before, Contents after) {
        var wide = before.tagNamed("ImageWidth");
        var high = before.tagNamed("ImageHeight");
        return !wide.isEmpty() && !high.isEmpty() && !wide.getFirst().equals(high.getFirst())
                && wide.getFirst().equals(after.tagNamed("ImageHeight").stream().findFirst().orElse(""))
                && high.getFirst().equals(after.tagNamed("ImageWidth").stream().findFirst().orElse(""));
    }

    private static void survives(CaseRun run, String field, boolean holds, String message, List<String> lost) {
        run.expect("survives." + field, holds, message);
        if (!holds) {
            lost.add(field);
        }
    }

    /**
     * Returns whether two colorants are the same but for the rounding of a white point adapted anew.
     *
     * @param first the three values of one, as ExifTool gives them
     * @param second those of the other
     * @return whether they are the same
     */
    public static boolean near(String first, String second) {
        var a = first.split(" ");
        var b = second.split(" ");
        for (var i = 0; i < 3; i++) {
            if (a.length != 3 || b.length != 3 || Math.abs(Double.parseDouble(a[i]) - Double.parseDouble(b[i])) > 0.001) {
                return false;
            }
        }
        return true;
    }

    /** Returns the density where the format itself keeps it, or that of the Exif block. */
    private static OptionalDouble density(Contents contents, String axis) {
        for (var field : List.of("File:PixelsPerMeter" + axis, "PNG-pHYs:PixelsPerUnit" + axis)) {
            var value = contents.tag(field);
            if (!value.isEmpty()) {
                return OptionalDouble.of(Double.parseDouble(value.getFirst()) * 0.0254);
            }
        }
        for (var group : List.of("JFIF:", "IFD0:")) {
            var value = contents.tag(group + axis + "Resolution");
            // a JFIF header without a unit gives the shape of a pixel, and the Exif block says the density
            if (!value.isEmpty() && !(group.equals("JFIF:") && contents.tag("JFIF:ResolutionUnit").contains("0"))) {
                var perCentimetre = contents.tag(group + "ResolutionUnit").contains(group.equals("JFIF:") ? "2" : "3");
                return OptionalDouble.of(Double.parseDouble(value.getFirst()) * (perCentimetre ? 2.54 : 1));
            }
        }
        return OptionalDouble.empty();
    }

    private static int depth(Contents contents) {
        for (var name : List.of("PNG:BitDepth", "IFD0:BitsPerSample", "File:BitsPerSample", "Meta:ImagePixelDepth",
                "QuickTime:ImagePixelDepth", "Jpeg2000:BitsPerSample", "File:BitDepth", "JXL:BitDepth")) {
            var value = contents.tag(name);
            if (!value.isEmpty()) {
                return Integer.parseInt(value.getFirst().split("\\D+")[0]);
            }
        }
        return 8;
    }
}

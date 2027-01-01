package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifValue;
import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.image.metadata.ImageMetadataEdit;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.metadata.XmpPacket;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Contents;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Pixels;
import com.github.auties00.smalt.testkit.harness.RichImages;
import com.github.auties00.smalt.testkit.harness.Survival;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/** What the edits of a picture's metadata change besides what they are asked to. */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: the metadata of pictures")
class PictureEditTest {
    /** The paths of the Exif block, of a new one too, by format. */
    private static final String EXIF = "(jpeg/APP1 Exif|png/eXIf|png/zTXt Raw profile type exif|WEBP/EXIF|WEBP/VP8X"
            + "|tiff|item Exif|item uri |Exif|meta(/(iinf|iref|idat|iprp/ipma|pitm))?|mdat|ftyp|JXL )";

    /** The paths of the XMP packet, of a new one too, by format. */
    private static final String XMP = "(jpeg/APP1 http://ns.adobe.com/x.*|png/iTXt XML:com.adobe.xmp|WEBP/XMP"
            + "|WEBP/VP8X|gif/FF XMP DataXMP|gif/version|tiff/IFD0/02BC|item mime|xml |brob|meta(/(iinf|iref|idat"
            + "|iprp/ipma|pitm))?|mdat|ftyp|JXL )";

    /** The toolkit an XMP writer names in every packet it writes. */
    private static final String TOOLKIT = "XMP-x:XMPToolkit";

    /** What the word location means in tags; {@code PrivacyJudge} holds the rule and its reasons. */
    private static final String PLACE = "(GPS|Composite|FLIR):.*|.*:.*(GPS|Latitude|Longitude|Altitude|City|State"
            + "|Province|Country|[Ll]ocation|Landmark)(?![a-z]).*";

    /**
     * One edit.
     *
     * @param name the name
     * @param edit makes the edit for a picture
     * @param declared what it may change
     * @param result the tag that must hold the value afterwards, or an empty string
     * @param value the value
     */
    private record Edit(String name, Maker edit, Contents.Declared declared, String result, String value) {
    }

    @FunctionalInterface
    private interface Maker {
        ImageMetadataEdit make(ImageMetadata metadata) throws Exception;
    }

    private static final List<Edit> EDITS = List.of(
            new Edit("nothing", metadata -> ImageMetadataEdit.keepAll(), Contents.Declared.of("", "", ""), "", ""),
            new Edit("orientation", metadata -> ImageMetadataEdit.builder().orientation(Orientation.ROTATE_90).build(),
                    Contents.Declared.of(EXIF + "(/IFD0/0112)?", ".*:(Orientation|Rotation)", ""), "IFD0:Orientation",
                    "6"),
            new Edit("artist", metadata -> ImageMetadataEdit.builder().exif(metadata.exif().orElse(ExifData.EMPTY)
                    .with(ExifData.Directory.IFD0, 0x013B, ExifValue.ofAscii("Somebody else"))).build(),
                    Contents.Declared.of(EXIF + "(/IFD0/013B)?", "IFD0:Artist", ""), "IFD0:Artist", "Somebody else"),
            new Edit("title", metadata -> ImageMetadataEdit.builder().xmp(metadata.xmp().orElse(XmpPacket.empty())
                    .with(XmpPacket.DC, "title", "A new title")).build(), Contents.Declared.of(XMP, "XMP-dc:Title|"
                    + TOOLKIT, ""), "XMP-dc:Title", "A new title"),
            new Edit("color-profile", metadata -> ImageMetadataEdit.builder().colorProfile(ColorProfile.displayP3())
                    .build(), Contents.Declared.of("jpeg/APP2 ICC_PROFILE|png/(iCCP|sRGB|gAMA|cHRM|cICP)|WEBP/(ICCP"
                    + "|VP8X)|gif/FF ICCRGBG1012|gif/version|tiff/IFD0/8773|bmp/profile|meta/(iprp/ipma|iprp/ipco/colr|iinf)|mdat",
                    // the longer header of a BMP file with a profile gives the masks and the space of its colors too
                    "ICC.*|PNG:ProfileName|File:(BMPVersion|(Alpha|Red|Green|Blue)Mask|ColorSpace|ProfileSize"
                            + "|ProfileDataOffset|RenderingIntent)|RIFF:WebP_Flags|(QuickTime|Meta|PNG):.*(Color|Gamma|SRGB"
                            + "|WhitePoint|Red|Green|Blue|Matrix|Transfer|Primaries|VideoFullRange).*", ""),
                    "", ""),
            new Edit("location", metadata -> ImageMetadataEdit.stripLocation(), Contents.Declared.of(XMP + "|" + EXIF
                    + "(/IFD\\d+-GPS/.*)?|jpeg/APP13 Photoshop/04(04|24|25)|jpeg/(APP1 FLIR|next/APP1 Exif.*)"
                    + "|png/zTXt Raw profile type iptc|tiff/IFD\\d+(-.*)?/(02BC|83BB|8649|8825)|item Exif/IFD0-GPS/.*",
                    PLACE + "|" + TOOLKIT + "|Photoshop:IPTCDigest|File:CurrentIPTCDigest", ""), "", ""));

    /**
     * The entries of Exif directories. The writer gives a text the end and the type the standard asks for and may move a
     * maker note whose offsets count from its own start: ExifTool then still reads the same. The value of the entry stays,
     * and a maker note stays byte for byte.
     */
    private static final java.util.regex.Pattern ENTRY = java.util.regex.Pattern.compile(
            "jpeg/APP1 Exif/IFD\\d[^/]*/((?!927C)[0-9A-F]{4}|927C position)");

    /** The rules that hold for a format whatever is edited. */
    private static Contents.Declared with(Contents.Declared declared, String format) {
        // JPEG XL files hold metadata compressed or not: the walk sees only the box, ExifTool reads both
        var parts = java.util.regex.Pattern.compile(format.startsWith("jxl") ? "Exif(/.*)?|xml |brob" : "(?!)");
        // a WebP file gets a header chunk with the size of the picture when it first holds metadata; the size itself is
        // compared by a rule of its own
        var tags = java.util.regex.Pattern.compile(format.equals("webp") ? "File:FileType|RIFF:(WebP_Flags|ImageWidth"
                + "|ImageHeight)" : "(?!)");
        return new Contents.Declared(declared.parts().or(parts.asMatchPredicate()), declared.tags().or(
                tags.asMatchPredicate()), declared.streams(),
                ENTRY.asMatchPredicate());
    }

    /** The formats that take an edit, where not every one does (README of smalt-image, metadata table). */
    private static boolean takes(String format, String edit) {
        if (format.equals("bmp")) {
            return List.of("nothing", "color-profile", "location").contains(edit);
        }
        return switch (edit) {
            case "orientation", "artist" -> !format.equals("gif");
            case "color-profile" -> !format.startsWith("jxl");
            default -> true;
        };
    }

    @TestFactory
    @DisplayName("an edit of a rich picture changes only what it declares")
    Stream<DynamicTest> rich() throws Exception {
        return Check.of(PictureEditTest.class).cases("edit", RichImages.cases(), (image, run) -> compare(
                Map.of(image.name(), Files.readAllBytes(Corpus.file(image.recipe()))), image.format(),
                EDITS.stream().filter(edit -> takes(image.format(), edit.name())).toList(), run));
    }

    /** One file in this many of a make is edited: ExifTool lists every tag of each, for each edit. */
    private static final int SAMPLE = 8;

    @TestFactory
    @DisplayName("an edit of a camera's picture changes only what it declares")
    Stream<DynamicTest> cameras() throws Exception {
        var makes = List.of("Apple", "Canon", "Casio", "DJI", "FLIR", "FujiFilm", "GE", "GoPro", "Google", "HP",
                "Hasselblad", "Huawei", "JVC", "Kodak", "Kyocera", "Leica", "Microsoft", "Minolta", "Motorola", "Nikon",
                "Nintendo", "Olympus", "Panasonic", "Pentax", "Reconyx", "Ricoh", "Samsung", "Sanyo", "Sigma", "Sony",
                "Xiaomi");
        return Check.of(PictureEditTest.class).cases("edit", makes.stream().map(make -> new Case<>("jpeg", "camera-"
                + make, make)).toList(), (make, run) -> {
            var files = new LinkedHashMap<String, byte[]>();
            var index = 0;
            for (var file : RasterTesting.untarGz(Conformance.vector("exiftool-samples-" + make + ".tar.gz"))
                    .entrySet()) {
                if (file.getKey().toLowerCase(Locale.ROOT).endsWith(".jpg") && file.getValue().length > 0
                        && index++ % SAMPLE == 0) {
                    files.put(file.getKey().substring(file.getKey().lastIndexOf('/') + 1), file.getValue());
                }
            }
            compare(files, "jpeg", EDITS.stream().filter(edit -> List.of("artist", "title", "location").contains(
                    edit.name())).toList(), run);
        });
    }

    /** One edited file, with its original. */
    private record Edited(Edit edit, String name, Path before, Path after) {
    }

    private static void compare(Map<String, byte[]> files, String format, List<Edit> edits, CaseRun run)
            throws Exception {
        var directory = Files.createTempDirectory(Scratch.directory("edits"), "picture");
        var extension = extension(format);
        try {
            var results = new ArrayList<Edited>();
            var paths = new ArrayList<Path>();
            for (var file : files.entrySet()) {
                var before = Files.write(directory.resolve(paths.size() + extension), file.getValue());
                paths.add(before);
                for (var edit : edits) {
                    try {
                        var edited = ImageMetadataEditor.apply(file.getValue(), edit.edit().make(ImageMetadata.read(
                                file.getValue())));
                        var after = Files.write(directory.resolve(paths.size() + extension), edited);
                        paths.add(after);
                        results.add(new Edited(edit, file.getKey(), before, after));
                    } catch (MediaException refusal) {
                        run.expect(edit.name() + "/refused", false, file.getKey() + ": " + refusal.getClass()
                                .getSimpleName() + ": " + refusal.getMessage());
                    }
                }
            }
            run.measure("files", files.size());
            var contents = Contents.pictures(run, paths);
            // the scans of the cameras' files are compared as parts, so only the few rich files are decoded
            var decoded = files.size() == 1 ? Pixels.of(paths.getFirst()) : List.<String>of();
            for (var result : results) {
                var after = contents.get(paths.indexOf(result.after()));
                var edit = result.edit();
                contents.get(paths.indexOf(result.before())).sameBut(run, after, with(edit.declared(), format),
                        edit.name(),
                        result.name());
                if (!decoded.isEmpty()) {
                    String found;
                    try {
                        found = Pixels.of(result.after()).equals(decoded) ? "" : "the samples are not the same";
                    } catch (IllegalStateException refusal) {
                        found = refusal.getMessage();
                    }
                    run.expect(edit.name() + "/pixels", found.isEmpty(), found);
                }
                for (var side : List.of("ImageWidth", "ImageHeight")) {
                    run.expect(edit.name() + "/size", sizes(after, side).equals(sizes(contents.get(paths.indexOf(
                            result.before())), side)), result.name() + ": " + side + " is " + sizes(after, side));
                }
                if (edit.name().equals("color-profile")) {
                    var profile = Survival.notDisplayP3(result.after());
                    run.expect("color-profile/edited", profile.isEmpty(), result.name() + ": " + profile);
                } else if (!edit.result().isEmpty()) {
                    run.expect(edit.name() + "/edited", after.tag(edit.result()).contains(edit.value())
                            // ExifTool passes over a directory at the offset of one in another chunk: the walk finds it
                            || after.tag(edit.result()).isEmpty() && format.equals("png") && after.parts().all()
                            .keySet().stream().anyMatch(part -> part.startsWith("png/eXIf/IFD0/")), result.name()
                            + ": " + edit.result() + " is not the new value");
                }
            }
        } finally {
            Folders.delete(directory);
        }
    }

    /** Returns the values that the headers of a file give for a side of its pictures. */
    private static java.util.Set<String> sizes(Contents contents, String side) {
        var sizes = new java.util.TreeSet<String>();
        for (var group : List.of("File", "PNG", "RIFF", "GIF", "IFD0")) {
            sizes.addAll(contents.tag(group + ":" + side));
        }
        return sizes;
    }

    static String extension(String format) {
        return format.equals("jpeg") ? ".jpg" : format.startsWith("jxl") ? ".jxl" : "." + format;
    }
}

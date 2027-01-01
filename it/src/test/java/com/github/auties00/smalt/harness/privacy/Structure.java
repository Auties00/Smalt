package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.testkit.harness.ExifTool;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The tags ExifTool gives for a picture that has no metadata: what a decoder needs, and the color profile, which
 * {@code stripAll} documents that it keeps. Every other tag is metadata, known to this list or not.
 */
final class Structure {
    /** Groups that hold nothing but the layout of the file; Adobe's segment says how the colors are coded. */
    private static final Set<String> GROUPS = Set.of("System", "ExifTool", "Composite", "JFIF", "Adobe", "PNG-pHYs",
            "MPF0", "MPImage1", "MPImage2", "MPImage3",
            // how a gain map is applied to its picture, which is drawn wrong without it
            "XMP-hdrgm", "XMP-HDRGainMap", "XMP-apdi");

    /** The tags of the layout in the groups that also hold metadata. */
    private static final Map<String, Set<String>> TAGS = Map.of(
            "File", Set.of("FileType", "FileTypeExtension", "MIMEType", "ImageWidth", "ImageHeight", "EncodingProcess",
                    "BitsPerSample", "ColorComponents", "YCbCrSubSampling", "ExifByteOrder", "BMPVersion", "Planes",
                    "BitDepth", "Compression", "ImageLength", "PixelsPerMeterX", "PixelsPerMeterY", "NumColors",
                    "NumImportantColors"),
            "PNG", Set.of("ImageWidth", "ImageHeight", "BitDepth", "ColorType", "Compression", "Filter", "Interlace",
                    "Palette", "Transparency", "Gamma", "SRGBRendering", "WhitePointX", "WhitePointY", "RedX", "RedY",
                    "GreenX", "GreenY", "BlueX", "BlueY", "ProfileName", "SignificantBits", "AnimationFrames",
                    "AnimationPlays"),
            // the name of the standard whose data a segment of a gain map holds
            "APP2", Set.of("UniformResourceName"),
            // the name of the library that wrote the packet of a gain map
            "XMP-x", Set.of("XMPToolkit"),
            "RIFF", Set.of("VP8Version", "ImageWidth", "ImageHeight", "HorizontalScale", "VerticalScale", "WebP_Flags",
                    "AlphaPreprocessing", "AlphaFiltering", "AlphaCompression", "AlphaIsUsed", "AnimationLoopCount",
                    "BackgroundColor", "FrameCount", "Duration"),
            "GIF", Set.of("GIFVersion", "PixelAspectRatio", "ImageWidth", "ImageHeight", "HasColorMap",
                    "ColorResolutionDepth",
                    "BitsPerPixel", "BackgroundColor", "FrameCount", "Duration", "AnimationIterations",
                    "TransparentColor"),
            // the entries TIFF 6.0 requires of an RGB or grayscale picture (sections 4 and 6), and what says how the
            // samples are coded
            "IFD0", Set.of("SubfileType", "ImageWidth", "ImageHeight", "BitsPerSample", "Compression",
                    "PhotometricInterpretation", "StripOffsets", "SamplesPerPixel", "RowsPerStrip", "StripByteCounts",
                    "XResolution", "YResolution", "PlanarConfiguration", "ResolutionUnit", "Predictor", "SampleFormat",
                    "ExtraSamples", "YCbCrCoefficients", "YCbCrSubSampling", "YCbCrPositioning", "ReferenceBlackWhite",
                    "WhitePoint", "PrimaryChromaticities", "TransferFunction"));

    /** The chunks of a PNG picture, its colors and its animation. */
    private static final List<String> PNG = List.of("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "cHRM", "gAMA", "iCCP", "sBIT",
            "sRGB", "cICP", "mDCV", "cLLI", "bKGD", "hIST", "pHYs", "sPLT", "acTL", "fcTL", "fdAT");

    /**
     * The properties of the items of HEIF and AVIF that say how a picture is coded, colored, laid out and shown, a pair for
     * two eyes included; not those that describe it: a name, a text for the blind, a date.
     */
    private static final List<String> PROPERTIES = List.of("ispe", "pixi", "colr", "pasp", "clap", "irot", "imir", "rloc",
            "auxC", "hvcC", "lhvC", "avcC", "vvcC", "vvnC", "av1C", "a1op", "a1lx", "j2kH", "jpgC", "uncC", "cmpd", "cmpC",
            "icef", "oinf", "tols", "lsel", "iscl", "mskC", "clli", "mdcv", "cclv", "amve", "ndwt", "reve", "cmin", "cmex",
            "free", "skip");

    private Structure() {
        throw new AssertionError();
    }

    /**
     * The parts of a file that has no metadata, by format: what the specifications list as the picture, its colors, its
     * times and what is needed to find and draw its gain map. A part no specification knows is not among them, and goes
     * unless {@link #needed} says that the picture needs it:
     *
     * <ul>
     * <li>JPEG: no reader needs a segment it does not know. Of the application segments Adobe's says how the colors are
     * coded, and the profile, the index of further images and the gain map belong to the picture.
     * <li>PNG: the first letter of a chunk is a capital if a reader must know the chunk to show the picture (section 5.4).
     * Of those a reader may pass over, the ones about color, transparency, density and animation belong to the picture.
     * <li>WebP and GIF: a reader passes over a chunk or an extension it does not know. A GIF has a block that draws text.
     * <li>TIFF: a reader passes over an entry it does not know (TIFF 6.0, section 2). The entries that say how the samples
     * are coded, those of the supplements and of the standards for profiles and tiles included, belong to the picture.
     * <li>HEIF and AVIF: a box nobody knows is passed over (ISO/IEC 14496-12, section 4.2), and so is a property that is
     * not marked as essential; a picture with an essential one nobody knows must not be shown without it (ISO/IEC
     * 23008-12, section 9.3.1), so it stays. An item of an unknown type is no picture; one from which a picture is put
     * together is not told apart, as no file has any.
     * <li>JPEG XL: a decoder passes over a box it does not know (ISO/IEC 18181-2).
     * <li>BMP has no place for such data.
     * </ul>
     *
     * Auxiliary images whose kind only their maker knows count as pictures here, and what is inside the boxes of a video is
     * not told apart: whether a place is in them is judged by the bytes of the whole file ({@code bytes}), as text and as
     * numbers. A place that only the samples of such a picture show is not found.
     */
    private static final Pattern PARTS = Pattern.compile(
            "jpeg(/next)*/(SOI|scan|(C|D)[0-9A-F]|APP0 JFIF|APP14 Adobe|APP2 ICC_PROFILE|APP2 urn:iso:std:iso:ts:21496.*"
                    + "|MPF/.*)|jpeg(/next)+/APP1 http://ns\\.adobe\\.com/xap/1\\.0/"
                    // PNG third edition, table 5.1, without the text, the time and the Exif chunks
                    + "|png/(" + String.join("|", PNG) + ")"
                    + "|WEBP/(VP8|VP8L|VP8X|ALPH|ANIM|ANMF|ICCP)"
                    + "|gif/(version|screen|image|01|F9|FF (NETSCAPE2\\.0|ANIMEXTS1\\.0|ICCRGBG1012))"
                    // sections 3 to 23 of TIFF 6.0 without the texts, then the supplements, the tiles of a picture coded
                    // as JPEG, the subsets of colors and the profile
                    + "|tiff/IFD\\d+(-Sub\\d*)*/(00F[EF]|010[0-36-9A]|011[15-9ABC]|012[0-589D]|013[D-F]|014[0-57]"
                    + "|015[2-7]|020[0-9]|021[1-4]|015[9AB]|80E[3-6]|8773)( data)?"
                    + "|bmp/.*"
                    + "|ftyp|styp|free|skip|mdat|idat|moov/.*"
                    + "|meta/(hdlr|pitm|iloc|iinf|iref|idat|free|skip|dinf/.*|grpl|iprp/ipma|iprp/ipco/("
                    + String.join("|", PROPERTIES) + "))"
                    + "|item (hvc1|lhv1|av01|avc1|vvc1|jpeg|j2k1|unci|mski|grid|iovl|iden|tmap)"
                    + "|JXL |jxlc|jxlp|jxll|jxli|jbrd|jhgm");

    /** {@return whether a part is one of a file without metadata} */
    static boolean allows(String part) {
        return PARTS.matcher(part).matches();
    }

    /**
     * Returns the parts of a file that no specification knows and that a reader must know to show the picture.
     *
     * @param file the file
     * @return the names {@link com.github.auties00.smalt.testkit.harness.Parts} gives them
     */
    static Set<String> needed(byte[] file) {
        var needed = new TreeSet<String>();
        var data = ByteBuffer.wrap(file);
        if (file.length > 8 && data.getLong(0) == 0x89504E470D0A1A0AL) {
            for (var at = 8; at + 12 <= file.length && data.getInt(at) >= 0 && data.getInt(at) <= file.length - at - 12;
                    at += 12 + data.getInt(at)) {
                if (file[at + 4] >= 'A' && file[at + 4] <= 'Z' && !PNG.contains(name(file, at + 4))) {
                    needed.add("png/" + name(file, at + 4));
                }
            }
        }
        var meta = box(data, 0, file.length, "meta");
        var iprp = meta == null ? null : box(data, meta[0] + 4, meta[1], "iprp");
        var ipco = iprp == null ? null : box(data, iprp[0], iprp[1], "ipco");
        if (ipco == null) {
            return needed;
        }
        var types = new ArrayList<String>();
        for (var at = ipco[0]; at + 8 <= ipco[1] && data.getInt(at) >= 8; at += data.getInt(at)) {
            types.add(name(file, at + 4));
        }
        // a file may have several lists, each telling which properties an item has
        for (var ipma = box(data, iprp[0], iprp[1], "ipma"); ipma != null; ipma = box(data, ipma[1], iprp[1], "ipma")) {
            var at = ipma[0] + 8;
            var wide = (file[ipma[0] + 3] & 1) != 0;
            for (var item = data.getInt(ipma[0] + 4); item > 0; item--) {
                at += file[ipma[0]] == 0 ? 2 : 4;
                for (var count = file[at++] & 0xFF; count > 0; count--, at += wide ? 2 : 1) {
                    var index = (wide ? data.getShort(at) & 0x7FFF : file[at] & 0x7F) - 1;
                    // the first bit of either
                    if (file[at] < 0 && index >= 0 && index < types.size() && !PROPERTIES.contains(types.get(index))) {
                        needed.add("meta/iprp/ipco/" + types.get(index));
                    }
                }
            }
        }
        return needed;
    }

    private static String name(byte[] file, int at) {
        return new String(file, at, 4, StandardCharsets.ISO_8859_1);
    }

    /** Returns where the contents of the first box of a type start and end, or null. */
    private static int[] box(ByteBuffer data, int from, int to, String type) {
        for (var at = from; at + 8 <= to; ) {
            var size = data.getInt(at) == 1 && at + 16 <= to ? data.getLong(at + 8) : data.getInt(at) & 0xFFFFFFFFL;
            if (size < 8 || size > to - at) {
                return null;
            }
            if (name(data.array(), at + 4).equals(type)) {
                return new int[]{at + (data.getInt(at) == 1 ? 16 : 8), (int) (at + size)};
            }
            at += (int) size;
        }
        return null;
    }

    static boolean allows(ExifTool.Tag tag) {
        // a date of zeros is how a box without a date is written
        return GROUPS.contains(tag.group()) || tag.value().startsWith("0000:00:00") || tag.group().startsWith("ICC")
                // the boxes that say how a HEIF or JPEG XL file is laid out: ExifTool files metadata under the groups
                // of the items and of the user data instead
                || Set.of("Meta", "QuickTime", "Jpeg2000", "JXL", "Track1").contains(tag.group())
                && !Set.of("Audio", "Author", "Location", "Time").contains(tag.category())
                || TAGS.getOrDefault(tag.group().replaceFirst("IFD\\d+", "IFD0"), Set.of()).contains(tag.name());
    }
}

package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Bytes;
import com.github.auties00.smalt.testkit.harness.RichImages.Field;
import com.github.auties00.smalt.testkit.harness.RichImages.Rich;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The pictures for what the owner decided on 2026-12-26 about the two removals: the city of a camera's clock, the map data
 * of GeoTIFF, blocks no specification knows, and names of places. Beside what has to go, each holds a neighbour that has to
 * stay, and for each kind there is one that holds nothing to remove.
 */
public final class RichRules {
    /** What the neighbours of a place say. */
    private static final String HEADLINE = "A headline";

    /**
     * A picture and what an edit must leave as it is.
     *
     * @param image the picture
     * @param tags the tags, as ExifTool names them, that {@code stripLocation} keeps
     * @param parts the parts, as {@link Parts} names them, that {@code stripAll} keeps
     * @param displayable whether a reader may show it; one with an unknown part it needs may not, and an edit may refuse it
     */
    public record Ruled(Rich image, List<String> tags, List<String> parts, boolean displayable) {
    }

    private RichRules() {
        throw new AssertionError();
    }

    /** {@return the pictures} */
    public static List<Ruled> images() {
        var rows = new ArrayList<Ruled>();
        // an entry of 0 is the city of a camera on which none is chosen
        for (var city : new int[]{20, 0}) {
            rows.add(location("jpeg", city == 0 ? "clock-without-city" : "clock-city", false, file ->
                    RichImages.withSegment(file, 1, RichImages.exif(canon(city))), "Canon:LensModel", "IFD0:Make"));
        }
        for (var kind : List.of("geotiff", "geotiff-transformation", "no-geotiff")) {
            rows.add(new Ruled(new Rich("tiff", kind, Recipe.java("tiff " + kind, "tif", List.of(), (inputs, output) ->
                    Files.write(output, new RichImages.Tiff().page(map(kind)).build())), !kind.equals("no-geotiff")),
                    List.of("IFD0:Artist", "IFD0:GDALNoData", "IFD0:XResolution"), List.of(), true));
        }

        // names of places as attributes, by the prefix and the namespace
        var core = "Iptc4xmpCore=\"http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/\"";
        var extension = "Iptc4xmpExt=\"http://iptc.org/std/Iptc4xmpExt/2008-02-29/\"";
        var photoshop = "photoshop=\"http://ns.adobe.com/photoshop/1.0/\"";
        for (var name : List.of(new String[]{extension, "LocationName"}, new String[]{extension, "City"},
                new String[]{extension, "Sublocation"}, new String[]{extension, "CountryName"},
                new String[]{extension, "ProvinceState"}, new String[]{photoshop, "City"},
                new String[]{photoshop, "State"}, new String[]{photoshop, "Country"}, new String[]{core, "Location"},
                new String[]{core, null})) {
            var prefix = name[0].substring(0, name[0].indexOf('='));
            var place = name[1] == null ? "" : " " + prefix + ":" + name[1] + "=\"" + Planted.CITY + "\"";
            var spaces = String.join(" xmlns:", "", core, extension, photoshop);
            // the address of the photographer is a city that stays
            var packet = Planted.xmp(true, false, spaces + place + " photoshop:Headline=\"" + HEADLINE + "\"")
                    .replace("/></rdf:RDF>", "><Iptc4xmpCore:CreatorContactInfo rdf:parseType=\"Resource\">"
                            + "<Iptc4xmpCore:CiAdrCity>Othertown</Iptc4xmpCore:CiAdrCity></Iptc4xmpCore:CreatorContactInfo>"
                            + "</rdf:Description></rdf:RDF>");
            rows.add(location("jpeg", name[1] == null ? "no-name-xmp" : "name-xmp-" + prefix + "-" + name[1],
                    name[1] != null, file -> RichImages.withSegment(file, 1, RichImages.xmp(packet)),
                    "XMP-photoshop:Headline", "XMP-xmpRights:Owner", "XMP-iptcCore:CreatorCity"));
        }
        // the data sets of IIM: the city, the sublocation, the state and the country
        for (var set : new int[]{90, 92, 95, 101, 0}) {
            var place = set == 0 ? new byte[0] : dataSet(set, Planted.CITY);
            rows.add(location("jpeg", set == 0 ? "no-name-iptc" : "name-iptc-" + set, set != 0, file ->
                    RichImages.withSegment(file, 13, RichImages.photoshop(0x0404, Bytes.concat(dataSet(80,
                            Planted.AUTHOR), place, dataSet(105, HEADLINE)))), "IPTC:By-line", "IPTC:Headline"));
        }

        // unknown blocks: some the picture does without, some it needs
        for (var type : List.of("prVt", "PrVt")) {
            var needed = type.equals("PrVt");
            rows.add(all("png", needed ? "unknown-critical-chunk" : "unknown-chunk", !needed, file -> RichImages.withChunk(
                    RichImages.withChunk(RichImages.withChunk(file, type, latin("private")), "tRNS", new byte[]{0, 1, 0, 2,
                            0, 3}), "gAMA", new byte[]{0, 0, (byte) 0xB1, (byte) 0x8F}), needed ? List.of("png/PrVt",
                    "png/tRNS", "png/gAMA", "png/IDAT") : List.of("png/tRNS", "png/gAMA", "png/IDAT")));
        }
        rows.add(new Ruled(new Rich("tiff", "unknown-tag", Recipe.java("tiff with an unknown tag", "tif", List.of(),
                (inputs, output) -> Files.write(output, new RichImages.Tiff().page(
                        new Field(0xE123, 2, 8, latin("private\0"))).build())), false), List.of(),
                List.of("tiff/IFD0/0111 data"), true));
        for (var format : List.of("heic", "avif")) {
            for (var essential : new boolean[]{false, true}) {
                var kept = new ArrayList<>(List.of("meta/iprp/ipco/ispe", "meta/iprp/ipco/" + (format.equals("heic")
                        ? "hvcC" : "av1C"), "item " + (format.equals("heic") ? "hvc1" : "av01")));
                if (essential) {
                    kept.add("meta/iprp/ipco/acme");
                }
                rows.add(all(format, essential ? "unknown-essential-property" : "unknown-boxes", !essential, file ->
                        heif(file, essential), kept));
            }
        }
        rows.add(all("jxl", "unknown-box", true, RichRules::jxl, List.of("jxlc")));
        return List.copyOf(rows);
    }

    private static Ruled location(String format, String name, boolean place, UnaryOperator<byte[]> change,
                                  String... tags) {
        return new Ruled(rich(format, name, place, change), List.of(tags), List.of(), true);
    }

    private static Ruled all(String format, String name, boolean displayable, UnaryOperator<byte[]> change,
                             List<String> parts) {
        return new Ruled(rich(format, name, false, change), List.of(), List.copyOf(parts), displayable);
    }

    private static Rich rich(String format, String name, boolean place, UnaryOperator<byte[]> change) {
        return new Rich(format, name, Recipe.java("rule " + name, format.equals("jpeg") ? "jpg" : format, List.of(
                RichImages.plain(format)), (inputs, output) -> Files.write(output, change.apply(Files.readAllBytes(
                inputs.getFirst())))), place);
    }

    private static byte[] latin(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] dataSet(int number, String text) {
        return Bytes.concat(new byte[]{0x1C, 2, (byte) number, 0, (byte) text.length()}, latin(text));
    }

    /** An Exif block with the maker note of a Canon: the settings of the clock, with the number of a city, and the lens. */
    private static byte[] canon(int city) {
        var lens = Arrays.copyOf(latin("EF50mm f/1.8"), 64);
        var out = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN).put(new byte[]{'I', 'I', 42, 0}).putInt(8);
        // 8: the first directory; 38: its text; 44: the Exif directory; 62: the note, whose offsets count from 0
        out.putShort((short) 2);
        entry(out, 0x010F, 2, 6, 38);
        entry(out, 0x8769, 4, 1, 44);
        out.putInt(0).put(latin("Canon\0"));
        out.putShort((short) 1);
        entry(out, 0x927C, 7, 30 + 16 + 64, 62);
        out.putInt(0);
        out.putShort((short) 2);
        entry(out, 0x0035, 4, 4, 92);
        entry(out, 0x0095, 2, 64, 108);
        out.putInt(0).putInt(16).putInt(60).putInt(city).putInt(0).put(lens);
        return Arrays.copyOf(out.array(), out.position());
    }

    private static void entry(ByteBuffer out, int tag, int type, int count, int value) {
        out.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    /** The author, the value of pixels without data, and the map data of GeoTIFF 1.1 for the planted position. */
    private static Field[] map(String kind) {
        var fields = new ArrayList<>(List.of(RichImages.author(), new Field(0xA481, 2, 6, latin("-9999\0"))));
        if (kind.equals("no-geotiff")) {
            return fields.toArray(Field[]::new);
        }
        if (kind.equals("geotiff")) {
            fields.add(new Field(0x830E, 12, 3, doubles(1e-5, 1e-5, 0)));
            fields.add(new Field(0x8482, 12, 6, doubles(0, 0, 0, Planted.DEGREES[1], Planted.DEGREES[0], 0)));
        } else {
            fields.add(new Field(0x85D8, 12, 16, doubles(1e-5, 0, 0, Planted.DEGREES[1], 0, -1e-5, 0,
                    Planted.DEGREES[0], 0, 0, 0, 0, 0, 0, 0, 1)));
        }
        var text = latin(Planted.CITY + "|\0");
        // geographic coordinates of WGS 84, a name for them, and an axis of the ellipsoid
        var keys = new int[]{1, 1, 0, 5, 1024, 0, 1, 2, 1025, 0, 1, 1, 2048, 0, 1, 4326, 2049, 0x87B1, text.length - 1, 0,
                2057, 0x87B0, 1, 0};
        var directory = ByteBuffer.allocate(2 * keys.length).order(ByteOrder.LITTLE_ENDIAN);
        for (var key : keys) {
            directory.putShort((short) key);
        }
        fields.add(new Field(0x87AF, 3, keys.length, directory.array()));
        fields.add(new Field(0x87B0, 12, 1, doubles(6378137)));
        fields.add(new Field(0x87B1, 2, text.length, text));
        return fields.toArray(Field[]::new);
    }

    private static byte[] doubles(double... values) {
        var out = ByteBuffer.allocate(8 * values.length).order(ByteOrder.LITTLE_ENDIAN);
        for (var value : values) {
            out.putDouble(value);
        }
        return out.array();
    }

    private static byte[] box(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length).putInt(8 + data.length).put(latin(type)).put(data).array();
    }

    /** A JPEG XL file, in boxes if it has none, with a box nobody knows. */
    private static byte[] jxl(byte[] file) {
        var boxed = file[0] == 0 ? file : Bytes.concat(box("JXL ", latin("\r\n\u0087\n")), box("ftyp",
                latin("jxl \0\0\0\0jxl ")), box("jxlc", file));
        return Bytes.concat(boxed, box("acme", latin("private")));
    }

    /**
     * Adds to a HEIC or AVIF file, each with data nobody knows: a property of the picture, an item, a box among those that
     * describe the items and one at the end of the file.
     *
     * @param file the file
     * @param essential whether the picture must not be shown without understanding the property
     */
    private static byte[] heif(byte[] file, boolean essential) {
        var edited = ByteBuffer.wrap(file.clone());
        var meta = find(file, 0, file.length, "meta");
        var iprp = find(file, meta + 12, end(file, meta), "iprp");
        var ipco = find(file, iprp + 8, end(file, iprp), "ipco");
        var ipma = find(file, iprp + 8, end(file, iprp), "ipma");
        var iinf = find(file, meta + 12, end(file, meta), "iinf");
        var iloc = find(file, meta + 12, end(file, meta), "iloc");
        var pitm = find(file, meta + 12, end(file, meta), "pitm");
        if (file[iinf + 8] != 0 || file[iloc + 8] > 1 || file[pitm + 8] != 0 || file[ipma + 8] != 0
                || (file[ipma + 11] & 1) != 0) {
            throw new IllegalArgumentException("the plain picture is written in another way");
        }
        var primary = edited.getShort(pitm + 12);

        var property = box("acme", latin("private1"));
        var index = 1;
        for (var at = ipco + 8; at < end(file, ipco); at = end(file, at)) {
            index++;
        }
        var association = -1;
        for (int i = 0, at = ipma + 16; i < edited.getInt(ipma + 12); i++, at += 3 + file[at + 2]) {
            if (edited.getShort(at) == primary) {
                association = at + 3 + file[at + 2];
                edited.put(at + 2, (byte) (file[at + 2] + 1));
            }
        }
        var item = box("infe", Bytes.concat(new byte[]{2, 0, 0, 0, 0, 99, 0, 0}, latin("acme\0")));
        edited.putShort(iinf + 12, (short) (edited.getShort(iinf + 12) + 1));
        var further = box("acmf", latin("private2"));

        var sizes = edited.getShort(iloc + 12) & 0xFFFF;
        var version = file[iloc + 8];
        if (sizes >> 8 != 0x44 || (sizes & 15) != 0 || (sizes >> 4 & 15) % 4 != 0 || (sizes >> 4 & 15) > 4) {
            throw new IllegalArgumentException("the locations are written in another way");
        }
        var base = sizes >> 4 & 15;
        var location = ByteBuffer.allocate(6 + (version == 1 ? 2 : 0) + base + 8).putShort((short) 99);
        location.position(location.position() + (version == 1 ? 4 : 2) + base);
        location.putShort((short) 1);
        var added = property.length + 1 + item.length + location.capacity() + further.length;
        location.putInt(file.length + added + 8).putInt(8);
        var count = edited.getShort(iloc + 14);
        edited.putShort(iloc + 14, (short) (count + 1));
        for (int i = 0, at = iloc + 16; i < count; i++) {
            var inside = version == 1 && (edited.getShort(at + 2) & 15) == 1;
            at += version == 1 ? 6 : 4;
            var from = base == 0 ? 0 : edited.getInt(at);
            var based = from > meta;
            if (based && !inside) {
                edited.putInt(at, from + added);
            }
            at += base;
            var extents = edited.getShort(at);
            at += 2;
            for (var j = 0; j < extents; j++, at += 8) {
                if (!based && !inside && edited.getInt(at) > meta) {
                    edited.putInt(at, edited.getInt(at) + added);
                }
            }
        }
        grow(edited, meta, added);
        grow(edited, iprp, property.length + 1);
        grow(edited, ipco, property.length);
        grow(edited, ipma, 1);
        grow(edited, iinf, item.length);
        grow(edited, iloc, location.capacity());

        var insertions = new java.util.TreeMap<Integer, byte[]>();
        insert(insertions, end(file, ipco), property);
        insert(insertions, association, new byte[]{(byte) (index | (essential ? 0x80 : 0))});
        insert(insertions, end(file, iinf), item);
        insert(insertions, end(file, iloc), location.array());
        insert(insertions, end(file, meta), further);
        var result = new java.io.ByteArrayOutputStream();
        var from = 0;
        for (var insertion : insertions.entrySet()) {
            result.write(edited.array(), from, insertion.getKey() - from);
            result.writeBytes(insertion.getValue());
            from = insertion.getKey();
        }
        result.write(edited.array(), from, file.length - from);
        result.writeBytes(box("acmg", latin("private3")));
        return result.toByteArray();
    }

    /** What is put at one place belongs to the inner box first. */
    private static void insert(java.util.TreeMap<Integer, byte[]> insertions, int at, byte[] data) {
        insertions.merge(at, data, Bytes::concat);
    }

    private static void grow(ByteBuffer file, int box, int growth) {
        file.putInt(box, file.getInt(box) + growth);
    }

    private static int end(byte[] file, int box) {
        return box + ByteBuffer.wrap(file).getInt(box);
    }

    private static int find(byte[] file, int from, int to, String type) {
        for (var at = from; at + 8 <= to; at = end(file, at)) {
            if (new String(file, at + 4, 4, StandardCharsets.ISO_8859_1).equals(type)) {
                return at;
            }
        }
        throw new IllegalArgumentException("no " + type + " in the plain picture");
    }
}

package com.github.auties00.smalt.testkit.harness;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * A made-up place and person that the harness puts into files, in the forms metadata stores them, and the search for what
 * is left of them in the bytes of a file, which needs no parser.
 */
public final class Planted {
    /** A name of a place that no other text holds. */
    public static final String CITY = "Zquorvale";

    /** The name of the author, which a removal of the location must keep and a removal of everything must not. */
    public static final String AUTHOR = "Zquilter Ombrey";

    /** The position in the form of ISO 6709, as phones write it into videos. */
    public static final String ISO_6709 = "+47.3846+008.5382+431.700/";

    /** The same latitude and longitude in degrees. */
    public static final double[] DEGREES = {47.3846, 8.5382};

    private static final int[] LATITUDE = {47, 1, 23, 1, 45_821, 1_000};

    private static final int[] LONGITUDE = {8, 1, 32, 1, 17_339, 1_000};

    private Planted() {
        throw new AssertionError();
    }

    /**
     * Returns a TIFF structure that holds the author and, on request, a GPS directory with the position.
     *
     * @param order the byte order
     * @param author whether to write the author
     * @param gps whether to write the position
     * @return the structure, as an Exif segment holds it after its signature
     */
    public static byte[] exif(ByteOrder order, boolean author, boolean gps) {
        var name = (AUTHOR + "\0").getBytes(StandardCharsets.US_ASCII);
        var out = ByteBuffer.allocate(512).order(order);
        out.put(order == ByteOrder.LITTLE_ENDIAN ? new byte[]{'I', 'I', 42, 0} : new byte[]{'M', 'M', 0, 42}).putInt(8);
        var entries = (author ? 1 : 0) + (gps ? 1 : 0);
        var data = 8 + 2 + 12 * entries + 4;
        out.putShort((short) entries);
        if (author) {
            out.putShort((short) 0x013B).putShort((short) 2).putInt(name.length).putInt(data);
        }
        var directory = data + (author ? name.length + (name.length & 1) : 0);
        if (gps) {
            out.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(directory);
        }
        out.putInt(0);
        if (author) {
            out.put(name);
        }
        if (gps) {
            out.position(directory);
            var values = directory + 2 + 12 * 4 + 4;
            out.putShort((short) 4);
            out.putShort((short) 1).putShort((short) 2).putInt(2).put(new byte[]{'N', 0, 0, 0});
            out.putShort((short) 2).putShort((short) 5).putInt(3).putInt(values);
            out.putShort((short) 3).putShort((short) 2).putInt(2).put(new byte[]{'E', 0, 0, 0});
            out.putShort((short) 4).putShort((short) 5).putInt(3).putInt(values + 24);
            out.putInt(0);
            out.put(rationals(LATITUDE, order)).put(rationals(LONGITUDE, order));
        }
        var bytes = new byte[out.position()];
        out.flip().get(bytes);
        return bytes;
    }

    private static byte[] rationals(int[] values, ByteOrder order) {
        var out = ByteBuffer.allocate(4 * values.length).order(order);
        for (var value : values) {
            out.putInt(value);
        }
        return out.array();
    }

    /**
     * Returns an XMP packet as phones write it: attributes, no wrapper and no padding.
     *
     * @param author whether it names the author
     * @param place whether it holds the position and the city
     * @param further further attributes, or an empty string
     * @return the packet
     */
    public static String xmp(boolean author, boolean place, String further) {
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF"
                + " xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description rdf:about=\"\""
                + (author ? " xmlns:xmpRights=\"http://ns.adobe.com/xap/1.0/rights/\" xmpRights:Owner=\"" + AUTHOR
                + "\"" : "")
                + (place ? " xmlns:exif=\"http://ns.adobe.com/exif/1.0/\" exif:GPSLatitude=\"47,23.76368N\""
                + " exif:GPSLongitude=\"8,32.28898E\" xmlns:photoshop=\"http://ns.adobe.com/photoshop/1.0/\""
                + " photoshop:City=\"" + CITY + "\"" : "")
                + further + "/></rdf:RDF></x:xmpmeta>";
    }

    /** {@return the IPTC data sets of the city and the author} */
    public static byte[] iptc() {
        var out = ByteBuffer.allocate(100);
        for (var field : List.of(new Object[]{90, CITY}, new Object[]{80, AUTHOR})) {
            var text = ((String) field[1]).getBytes(StandardCharsets.US_ASCII);
            out.put((byte) 0x1C).put((byte) 2).put(((Integer) field[0]).byteValue()).putShort((short) text.length)
                    .put(text);
        }
        var bytes = new byte[out.position()];
        out.flip().get(bytes);
        return bytes;
    }

    /**
     * Searches the bytes of a file for the place.
     *
     * @param file the file
     * @return the forms found, for a report
     */
    public static List<String> placeIn(byte[] file) {
        var found = new TreeSet<String>();
        for (var order : List.of(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            search(file, rationals(LATITUDE, order), "EXIF latitude", found);
            search(file, rationals(LONGITUDE, order), "EXIF longitude", found);
        }
        // the box of 3GPP TS 26.244 holds the longitude and the latitude with 16 bits after the point
        search(file, ByteBuffer.allocate(8).putInt((int) (8.5382 * 65536)).putInt((int) (47.3846 * 65536)).array(),
                "3GPP position", found);
        text(file, CITY, "city name", found);
        text(file, "47,23.76368", "XMP latitude", found);
        text(file, "8,32.28898", "XMP longitude", found);
        text(file, "47.3846", "ISO 6709 latitude", found);
        text(file, "8.5382", "ISO 6709 longitude", found);
        return new ArrayList<>(found);
    }

    /**
     * Searches the bytes of a file for the author.
     *
     * @param file the file
     * @return whether the name is there
     */
    public static boolean authorIn(byte[] file) {
        var found = new TreeSet<String>();
        text(file, AUTHOR, "author", found);
        return !found.isEmpty();
    }

    private static void text(byte[] file, String text, String name, TreeSet<String> found) {
        for (var charset : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
            search(file, text.getBytes(charset), name, found);
        }
    }

    private static void search(byte[] file, byte[] wanted, String name, TreeSet<String> found) {
        if (indexOf(file, wanted, 0) >= 0) {
            found.add(name);
        }
    }

    /**
     * Returns the first position of some bytes.
     *
     * @param file the bytes to search
     * @param wanted the bytes to find
     * @param from the position to start at
     * @return the position, or -1
     */
    public static int indexOf(byte[] file, byte[] wanted, int from) {
        for (var at = from; at <= file.length - wanted.length; at++) {
            if (file[at] != wanted[0]) {
                continue;
            }
            var i = 1;
            while (i < wanted.length && file[at + i] == wanted[i]) {
                i++;
            }
            if (i == wanted.length) {
                return at;
            }
        }
        return -1;
    }
}

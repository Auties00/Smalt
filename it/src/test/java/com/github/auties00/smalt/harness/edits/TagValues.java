package com.github.auties00.smalt.harness.edits;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What the text tags of a file say, whatever format says it. {@code TagEditor} documents that a write stores every tag in
 * every format the file keeps and under the standard name of each, so a comment may move from one frame to another; the
 * check is that nothing is lost, altered or made up on the way. The outside readers' names for the common tags are
 * brought to one name each, and a track number with a total is two values.
 */
final class TagValues {
    private static final Map<String, String> NAMES = Map.ofEntries(Map.entry("title", "title"), Map.entry("tit2",
                    "title"), Map.entry("nam", "title"), Map.entry("inam", "title"), Map.entry("artist", "artist"),
            Map.entry("author", "artist"), Map.entry("tpe1", "artist"), Map.entry("art", "artist"), Map.entry("iart",
                    "artist"), Map.entry("comment", "comment"), Map.entry("comments", "comment"), Map.entry("comm",
                    "comment"), Map.entry("cmt", "comment"), Map.entry("icmt", "comment"), Map.entry("annotation",
                    "comment"), Map.entry("track", "track"), Map.entry("tracknumber", "track"), Map.entry("trck",
                    "track"), Map.entry("trkn", "track"), Map.entry("itrk", "track"), Map.entry("tracktotal", "total"),
            Map.entry("genre", "genre"), Map.entry("tcon", "genre"), Map.entry("gen", "genre"), Map.entry("ignr",
                    "genre"), Map.entry("encoder", "encoder"), Map.entry("software", "encoder"), Map.entry("isft",
                    "encoder"), Map.entry("softwareversion", "encoder"), Map.entry("userdataswr", "encoder"),
            Map.entry("description", "description"), Map.entry("userdatades", "description"),
            // an item of the APE tag of a test file
            Map.entry("vendoritem", "vendoritem"));

    /** The text of a frame for tags without a frame of their own: a description, then the value. */
    private static final Pattern DESCRIBED = Pattern.compile("\\(([^)]*)\\) (.*)|([^=]*)=(.*)", Pattern.DOTALL);

    private final Set<String> values = new TreeSet<>();

    /** {@return the common name of a tag, or {@code null} if it has none here} */
    static String name(String tag) {
        return NAMES.get(tag.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""));
    }

    /**
     * Adds a tag.
     *
     * @param tag the name a reader gives it, without its group
     * @param value the value
     * @return whether the tag is one of the common ones
     */
    boolean add(String tag, String value) {
        var name = name(tag);
        if (tag.equals("TXXX") || tag.equals("UserDefinedText")) {
            var described = DESCRIBED.matcher(value);
            if (described.matches()) {
                name = name(described.group(1) != null ? described.group(1) : described.group(3));
                value = described.group(2) != null ? described.group(2) : described.group(4);
            }
        }
        if (name == null) {
            return false;
        }
        if (name.equals("track")) {
            var numbers = value.replaceAll("[^0-9]+", " ").trim().split(" ");
            values.add("track=" + numbers[0]);
            if (numbers.length > 1 && !numbers[1].equals("0")) {
                values.add("total=" + numbers[1]);
            }
        } else if (!value.isBlank()) {
            values.add(name + "=" + value);
        }
        return true;
    }

    /** {@return the values, each as {@code name=value}} */
    Set<String> all() {
        return values;
    }
}

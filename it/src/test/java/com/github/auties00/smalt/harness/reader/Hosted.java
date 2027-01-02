package com.github.auties00.smalt.harness.reader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** The hosted media files, and the few that cannot be judged on their own, which the report lists as skipped. */
public final class Hosted {
    private static final Pattern MEDIA = Pattern.compile(".*\\.(mp4|mov|m4a|m4v|3gp|mkv|webm|mka|ts|m2ts|ogg|opus|oga|"
            + "flac|mp3|wav|aiff|aif|aac|amr|caf)");

    /** Why the files a pattern names in full are left out. */
    private static final Map<Pattern, String> LEFT_OUT = Map.of(
            Pattern.compile("chromium-bear-1280x720-hls-sample-aes\\.ts"),
            "a segment whose samples are encrypted with a key that Chromium does not publish beside it");

    /** The segments whose samples are encrypted with a key that is hosted too, and the number of each. */
    private static final Pattern KEYED = Pattern.compile("(usp-tears-of-steel-sample-aes)-s(\\d+)\\.ts");

    /** Files that their suites made invalid, for a reader to refuse. */
    private static final Pattern INVALID = Pattern.compile("libbw64-rect_24bit_(nods64|noriff|nowave|wrong_fmt_size)\\"
            + ".wav");

    /** Files that their suites made invalid, for a reader to survive: some are read, in part. */
    private static final Pattern DAMAGED = Pattern.compile("taglib-(garbage|excessive_alloc|infloop|segfault|"
            + "invalid-chunk|invalid-frames\\d|zero-size-chunk|compressed_id3_frame_invalid)\\.\\w+|"
            + "fate-mov-(faststart-4gb-overflow|invalid_elst_entry_count)\\.mov");

    /** The segments of a presentation of which another file is the initialization segment. */
    private static final Pattern SEGMENT = Pattern.compile("(mpegff-mp4-live-LastTime-depRep)-(R\\d)-(\\d+)\\.mp4");

    private Hosted() {
        throw new AssertionError();
    }

    /** {@return the list of the hosted files} */
    public static Path manifest() {
        return root().resolve("tools").resolve("testdata").resolve("vectors.tsv");
    }

    /** {@return the names of the files, from the manifest} */
    public static List<String> media() throws IOException {
        return Files.readAllLines(manifest()).stream()
                .filter(line -> line.startsWith("containers\t")).map(line -> line.split("\t")[1])
                .filter(name -> MEDIA.matcher(name).matches()).toList();
    }

    private static final com.github.auties00.smalt.testkit.harness.Recipe.Maker JOIN = (inputs, output) -> {
        try (var out = Files.newOutputStream(output)) {
            for (var input : inputs) {
                Files.copy(input, out);
            }
        }
    };

    public static boolean invalid(String name) {
        return INVALID.matcher(name).matches();
    }

    public static boolean damaged(String name) {
        return DAMAGED.matcher(name).matches();
    }

    /** {@return a file, a segment with its initialization segment before it and those that follow it behind} */
    public static com.github.auties00.smalt.testkit.harness.Recipe recipe(String name) throws IOException {
        var segment = SEGMENT.matcher(name);
        if (!segment.matches()) {
            return com.github.auties00.smalt.testkit.harness.Recipe.hosted(name);
        }
        var parts = new java.util.ArrayList<>(List.of(com.github.auties00.smalt.testkit.harness.Recipe.hosted(segment
                .group(1) + ".mp4")));
        for (var other : media()) {
            if (other.startsWith(segment.group(1) + "-" + segment.group(2)) && other.compareTo(name) >= 0) {
                parts.add(com.github.auties00.smalt.testkit.harness.Recipe.hosted(other));
            }
        }
        return com.github.auties00.smalt.testkit.harness.Recipe.java("joined-segments", "mp4", parts, JOIN);
    }

    /**
     * {@return the playlist of an encrypted segment and nothing else, with its key beside it, or empty for a file that
     * is read by itself}
     */
    public static Optional<Path> playlist(String name) throws Exception {
        var segment = KEYED.matcher(name);
        if (!segment.matches()) {
            return Optional.empty();
        }
        var directory = com.github.auties00.smalt.testkit.Scratch.directory("reader").resolve("keyed-" + segment
                .group(2));
        Files.createDirectories(directory);
        for (var file : List.of(name, segment.group(1) + "-aes.key")) {
            Files.write(directory.resolve(file), Files.readAllBytes(com.github.auties00.smalt.testkit.harness.Corpus
                    .file(com.github.auties00.smalt.testkit.harness.Recipe.hosted(file))));
        }
        // the number of the segment is its initialization vector (RFC 8216 section 5.2)
        return Optional.of(Files.writeString(directory.resolve("segment.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:5
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MEDIA-SEQUENCE:%s
                #EXT-X-TARGETDURATION:4
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="%s-aes.key"
                #EXTINF:4,
                %s
                #EXT-X-ENDLIST
                """.formatted(segment.group(2), segment.group(1), name)));
    }

    /** {@return why a file cannot be judged, or empty for one that can} */
    public static Optional<String> leftOut(String name) {
        return LEFT_OUT.entrySet().stream().filter(entry -> entry.getKey().matcher(name).matches())
                .map(Map.Entry::getValue).findFirst();
    }

    private static Path root() {
        var directory = Path.of("").toAbsolutePath();
        while (!Files.isDirectory(directory.resolve("tools").resolve("testdata"))) {
            directory = directory.getParent();
        }
        return directory;
    }
}

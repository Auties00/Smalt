package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The conformance streams of H.264 (ITU-T H.264.1) and HEVC (H.265.1), each in an archive with its decoded pictures. */
final class StreamSet {
    private static final Pattern STREAM = Pattern.compile("(?i).*\\.(264|h264|jsv|jvt|26l|avc|bit|bits|bin|265|h265|hevc)");

    /** A stream that is hosted without an archive. */
    private static final Pattern ALONE = Pattern.compile(".*\\.(bits|264|265)");

    private static final Pattern PICTURES = Pattern.compile("(?i).*\\.(yuv|qcif|cif)");

    private static final Pattern CHECKSUM = Pattern.compile("(?<![0-9a-fA-F])[0-9a-fA-F]{32}(?![0-9a-fA-F])");

    private StreamSet() {
        throw new AssertionError();
    }

    static List<Case<String>> cases(String codec) throws IOException {
        return Conformance.vectors(codec + "-").stream().filter(name -> name.endsWith(".zip") || ALONE.matcher(name).matches()).map(name -> new Case<>(codec,
                name.substring(codec.length() + 1, name.lastIndexOf('.')), name)).toList();
    }

    /** Takes the stream out of an archive into a file of its own. */
    static Path stream(String archive, Path directory) throws IOException {
        if (ALONE.matcher(archive).matches()) {
            return Files.copy(Conformance.vector(archive), directory.resolve(archive.startsWith("h264") ? "stream.264" : "stream.265"));
        }
        try (var zip = new ZipFile(Conformance.vector(archive).toFile())) {
            var entry = entries(zip, STREAM).stream().max(Comparator.comparingLong(ZipEntry::getSize)).orElseThrow(
                    () -> new IllegalStateException("no stream in " + archive));
            var file = directory.resolve(archive.startsWith("h264") ? "stream.264" : "stream.265");
            try (var input = zip.getInputStream(entry)) {
                Files.copy(input, file);
            }
            return file;
        }
    }

    /** States that the pictures are those of the archive; returns whether it brings any. */
    static boolean judge(CaseRun run, String archive, Film film) throws IOException {
        if (ALONE.matcher(archive).matches()) {
            // the stream stands alone, without an archive that could hold a reference
            return reference(run, archive, film);
        }
        try (var zip = new ZipFile(Conformance.vector(archive).toFile())) {
            var wrong = new ArrayList<String>();
            for (var entry : entries(zip, PICTURES)) {
                try (var input = zip.getInputStream(entry)) {
                    var found = film.wrong(input, entry.getSize(), archive.contains("alphaconformanceG"));
                    if (found.isEmpty()) {
                        run.measure("reference", entry.getName());
                        run.expect("reference.pictures", true, "");
                        return true;
                    }
                    wrong.add(entry.getName() + ": " + found.get());
                }
            }
            var sums = new ArrayList<String>();
            for (var entry : zip.stream().filter(entry -> entry.getName().matches("(?i).*(\\.md5|md5[^/]*\\.txt)")).toList()) {
                try (var input = zip.getInputStream(entry)) {
                    var matcher = CHECKSUM.matcher(new String(input.readAllBytes(), StandardCharsets.ISO_8859_1));
                    while (matcher.find()) {
                        sums.add(matcher.group().toLowerCase(java.util.Locale.ROOT));
                    }
                }
            }
            if (sums.contains(film.whole()) || sums.contains(film.filled())) {
                run.measure("reference", "MD5");
                run.expect("reference.pictures", true, "");
                return true;
            }
            // the checksum of the stream itself often stands beside that of its pictures
            try (var input = zip.getInputStream(entries(zip, STREAM).stream().max(Comparator.comparingLong(ZipEntry::getSize))
                    .orElseThrow())) {
                sums.remove(java.util.HexFormat.of().formatHex(Film.md5().digest(input.readAllBytes())));
            }
            if (!sums.isEmpty()) {
                wrong.add("no checksum of " + sums + " is that of the pictures, " + film.whole());
            }
            run.expect("reference.pictures", wrong.isEmpty(), String.valueOf(wrong));
            return wrong.isEmpty() && reference(run, archive, film);
        }
    }

    /** States that the pictures are those of the reference decoder; returns whether it has decoded this stream. */
    private static boolean reference(CaseRun run, String archive, Film film) throws IOException {
        var decoded = decoded(archive);
        if (decoded.isEmpty()) {
            return false;
        }
        run.measure("reference", "the reference decoder of ITU-T and ISO/IEC");
        run.expect("reference.decoder", decoded.contains(film.whole()), film.pictures().size() + " pictures of checksum " + film.whole() + ", not " + decoded);
        return true;
    }

    /**
     * {@return the checksums of all pictures by the reference decoder of H.264 for an archive that has neither pictures nor a checksum, or none}
     * They were made by {@code ldecod} of JM 19.0 (iphome.hhi.de/suehring, the software of ISO/IEC 14496-5 and ITU-T H.264.2): {@code ldecod
     * -p InputFile=<stream> -p OutputFile=<pictures>}, samples of more than 8 bits as two bytes, the low one first.
     */
    private static List<String> decoded(String archive) throws IOException {
        try (var table = StreamSet.class.getResourceAsStream("h264-reference-decoder.tsv")) {
            return new String(java.util.Objects.requireNonNull(table, "the table of checksums").readAllBytes(), StandardCharsets.UTF_8).lines().filter(line
                    -> !line.startsWith("#")).map(line -> line.split("\t")).filter(line -> archive.matches("h264-\\Q" + line[0]
                    + "\\E\\.(zip|bits)")).flatMap(line -> java.util.Arrays.stream(line).skip(1)).toList();
        }
    }

    private static List<? extends ZipEntry> entries(ZipFile zip, Pattern name) {
        return zip.stream().filter(entry -> !entry.isDirectory() && !entry.getName().startsWith("__MACOSX") && !entry.getName()
                .matches(".*/\\._[^/]*") && name.matcher(entry.getName()).matches()).toList();
    }
}

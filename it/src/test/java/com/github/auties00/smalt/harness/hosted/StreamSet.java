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

    private static final Pattern PICTURES = Pattern.compile("(?i).*\\.(yuv|qcif|cif)");

    private static final Pattern CHECKSUM = Pattern.compile("(?<![0-9a-fA-F])[0-9a-fA-F]{32}(?![0-9a-fA-F])");

    private StreamSet() {
        throw new AssertionError();
    }

    static List<Case<String>> cases(String codec) throws IOException {
        return Conformance.vectors(codec + "-").stream().filter(name -> name.endsWith(".zip")).map(name -> new Case<>(codec, name
                .substring(codec.length() + 1, name.length() - 4), name)).toList();
    }

    /** Takes the stream out of an archive into a file of its own. */
    static Path stream(String archive, Path directory) throws IOException {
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
        try (var zip = new ZipFile(Conformance.vector(archive).toFile())) {
            var wrong = new ArrayList<String>();
            for (var entry : entries(zip, PICTURES)) {
                try (var input = zip.getInputStream(entry)) {
                    var found = film.wrong(input, entry.getSize());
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
            return false;
        }
    }

    private static List<? extends ZipEntry> entries(ZipFile zip, Pattern name) {
        return zip.stream().filter(entry -> !entry.isDirectory() && !entry.getName().startsWith("__MACOSX") && !entry.getName()
                .matches(".*/\\._[^/]*") && name.matcher(entry.getName()).matches()).toList();
    }
}

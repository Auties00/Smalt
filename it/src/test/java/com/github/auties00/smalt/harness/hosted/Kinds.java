package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.harness.reader.Hosted;
import com.github.auties00.smalt.testkit.Conformance;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a hosted file without a case of its own is, each time with the proof: a claim that nothing proves does not count. What stays without proof
 * stands by name in {@code unproven.txt}.
 */
final class Kinds {
    private static final Pattern FONT = Pattern.compile("(?i).*\\.(otf|ttf)");

    private static final Pattern SEGMENT = Pattern.compile("(?i).*\\.(m4s|m4s\\.gz|ts|ec3|aac|mp4|mp4\\.gz|cmfm|3gs|m3u8|webvtt)");

    private static final Pattern MANIFEST = Pattern.compile("(?i).*\\.(mpd|m3u8)");

    /** The endings of what describes or holds the decoded content of the file of the same name before them. */
    private static final Pattern RESULT = Pattern.compile("(?i)(_gpac)?\\.json|(\\.\\w+)?\\.(md5|res(\\.\\d)?|npy|pam|pgm|ppm|pfm|conf|rgba|txt|dump|raw"
            + "|meta|inf|scan|608|708|ccd|le|s16|pcm|yuv|rgb\\.gz|pcm\\.gz)");

    private static final Pattern ADDRESS = Pattern.compile("(?:media|initialization|sourceURL|URI)=\"([^\"]+)\"|<BaseURL[^>]*>([^<]+)<|^([^#\\s].*)$",
            Pattern.MULTILINE);

    private final Set<String> played;

    private final List<String> all;

    private final Map<String, List<Pattern>> manifests = new LinkedHashMap<>();

    private final Set<String> named = new HashSet<>();

    Kinds(Set<String> played, List<String> all) throws IOException {
        this.played = played;
        this.all = all;
        for (var name : all) {
            if (MANIFEST.matcher(name).matches()) {
                manifests.put(name, addresses(name));
            }
        }
        // the sources of the tests stand in the same repository, those of this check prove nothing about themselves
        var literal = Pattern.compile("\"([^\"\\\\\n]{4,})\"");
        for (var module : List.of("core", "image", "audio", "video", "mpeg", "capture", "it")) {
            var root = Hosted.manifest().toAbsolutePath().getParent().getParent().getParent().resolve(module)
                    .resolve("src/test/java");
            if (!Files.isDirectory(root)) {
                throw new IllegalStateException("no sources of tests in " + root);
            }
            try (var files = Files.walk(root)) {
                for (var file : files.filter(file -> file.toString().endsWith(".java") && !file.toString().replace('\\', '/').contains("harness/hosted/"))
                        .toList()) {
                    literal.matcher(Files.readString(file)).results().forEach(found -> {
                        // a row of a table of cases has the name as one of its columns
                        named.addAll(List.of(found.group(1).split("[\\s,;|]+")));
                        if (file.endsWith("FileFormatConformanceTest.java")) {
                            // it gives the path in the suite, of which the hosted file has the last part
                            named.add("mpegff-" + found.group(1).substring(found.group(1).lastIndexOf('/') + 1));
                        }
                    });
                }
            }
        }
    }

    /** {@return what a file is, and by what that is proven, or nothing} */
    Optional<String> of(String name) throws IOException {
        if (FONT.matcher(name).matches()) {
            var start = start(name, 4);
            return Arrays.equals(start, new byte[]{0, 1, 0, 0}) || List.of("OTTO", "true", "ttcf").contains(new String(start, StandardCharsets.ISO_8859_1))
                    ? Optional.of("a font, by its first bytes") : Optional.empty();
        }
        if (name.endsWith(".icc") && start(name, 40).length == 40 && new String(start(name, 40), 36, 4, StandardCharsets.ISO_8859_1).equals("acsp")) {
            return Optional.of("a color profile, by its signature");
        }
        for (var at = name.indexOf('.'); at > 0; at = name.indexOf('.', at + 1)) {
            var stem = name.substring(0, at).replaceFirst("_gpac$", "");
            if (!RESULT.matcher(name.substring(stem.length())).matches()) {
                continue;
            }
            var beside = all.stream().filter(file -> !file.equals(name) && file.startsWith(stem + ".") && (played.contains(file)
                    || named.contains(file)))
                    .findFirst();
            if (beside.isPresent()) {
                return Optional.of("the content or the description of a file with a case, by its name: " + beside.get());
            }
        }
        if (SEGMENT.matcher(name).matches()) {
            for (var manifest : manifests.entrySet()) {
                if (manifest.getKey().equals(name)) {
                    continue;
                }
                for (var address : manifest.getValue()) {
                    if (address.matcher(name.replaceFirst("\\.gz$", "")).matches()) {
                        return Optional.of("a part of a stream, by its manifest: " + manifest.getKey());
                    }
                }
            }
        }
        return named.contains(name) ? Optional.of("the input of another test, which names it") : Optional.empty();
    }

    /** {@return the names that the addresses in a manifest have among the hosted files, which hold their folders with a hyphen} */
    private static List<Pattern> addresses(String manifest) throws IOException {
        // a file belongs to a manifest only within the same set, which the first two words of the name state
        var set = Pattern.compile("^[^-]+-[^-]+").matcher(manifest);
        var prefix = set.find() ? Pattern.quote(set.group()) : Pattern.quote(manifest);
        return ADDRESS.matcher(Files.readString(Conformance.vector(manifest), StandardCharsets.ISO_8859_1)).results().map(found -> found.group(1) != null
                ? found.group(1) : found.group(2) != null ? found.group(2) : found.group(3)).map(address -> address.strip().replaceAll("[?#].*", "")
                .replaceFirst("^https?://", "").replaceFirst("^(\\.\\./|\\./)+", "")).filter(address -> address.contains(".") && !address.endsWith("/"))
                .distinct().map(address -> Pattern.compile(prefix + "-(.*-)?" + Arrays.stream(address.replace('/', '-')
                        // a template stands for any number, time or name
                        .replaceAll("\\$[^$]+\\$", "\t").split("\t", -1)).map(Pattern::quote).collect(java.util.stream.Collectors.joining(".+"))))
                .toList();
    }

    private static byte[] start(String name, int length) throws IOException {
        try (var input = Files.newInputStream(Conformance.vector(name))) {
            return input.readNBytes(length);
        }
    }
}

package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** The streams of libvpx, libaom and dav1d, whose projects publish the checksum of their pictures. */
final class VectorSet {
    private static final Pattern VECTOR = Pattern.compile("(vp[89]\\d?-|av1-|dav1d-).*\\.(ivf|webm|mkv|obu)|(chromium|smalt)-.*\\.ivf|"
            + "chromium-av1-monochrome-.*");

    /** Streams that were made to harm a decoder. */
    static final Pattern HARMFUL = Pattern.compile("(av1-)?invalid-.*\\.(ivf|webm)|dav1d-oss-fuzz-.*(?<!build)");

    private VectorSet() {
        throw new AssertionError();
    }

    static List<Case<String>> cases() throws IOException {
        return Conformance.vectors("").stream().filter(name -> VECTOR.matcher(name).matches() && !HARMFUL.matcher(name).matches())
                .map(name -> new Case<>(name.substring(0, name.indexOf('-')), name, name)).toList();
    }

    static List<Case<String>> harmful() throws IOException {
        return Conformance.vectors("").stream().filter(name -> HARMFUL.matcher(name).matches()).map(name -> new Case<>("harmful",
                name, name)).toList();
    }

    /** {@return the file itself where Smalt reads it, or its stream in a container} */
    static Path file(CaseRun run, String name, Path directory) throws Exception {
        var vector = Conformance.vector(name);
        return name.matches(".*\\.(webm|mkv)") ? vector : VideoRules.contain(run, vector, directory);
    }

    /** {@return the pictures with the file that they come from, or nothing for a stream that is refused} */
    static Optional<VideoRules.Contained> contained(CaseRun run, String name, Path directory) throws Exception {
        var vector = Conformance.vector(name);
        if (!name.matches(".*\\.(webm|mkv)")) {
            // units of a stream without a container, which mkvmerge knows by their name only
            return VideoRules.contained(run, name.startsWith("chromium-av1-monochrome-") ? Files.copy(vector, directory.resolve(
                    "units.obu")) : vector, directory);
        }
        return Optional.ofNullable(VideoRules.show(run, vector, "opens")).map(film -> new VideoRules.Contained(vector, film));
    }

    /** States that the pictures are those of the project; returns whether it publishes any checksum. */
    static boolean judge(CaseRun run, String name, Film film) throws IOException {
        if (Conformance.listed(name + ".md5")) {
            var sums = Files.readAllLines(Conformance.vector(name + ".md5")).stream().filter(line -> !line.isBlank()).map(line ->
                    line.strip().split("\\s+")[0]).toList();
            var wrong = sums.size() == 1 && film.pictures().size() != 1 ? whole(film, sums.getFirst()) : film.wrong(sums);
            run.measure("reference", sums.size() + " MD5");
            run.expect("reference.pictures", wrong.isEmpty(), wrong.orElse(""));
            return true;
        }
        // the checksum of this one is that of the pictures without their grain, as ffmpeg shows when it only exports the grain: ffmpeg judges
        if (!name.startsWith("dav1d-") || name.equals("dav1d-8-bit-features-ccvb_film_grain.ivf")) {
            return false;
        }
        var parts = name.split("-", 5);
        var list = String.join("-", List.of(parts).subList(0, 4)) + "-meson.build";
        if (!Conformance.listed(list)) {
            return false;
        }
        var matcher = Pattern.compile("files\\('" + Pattern.quote(parts[4]) + "'\\)\\s*,\\s*'([0-9a-f]{32})'").matcher(Files
                .readString(Conformance.vector(list)));
        if (!matcher.find()) {
            return false;
        }
        var wrong = whole(film, matcher.group(1));
        run.measure("reference", "MD5 of all");
        run.expect("reference.pictures", wrong.isEmpty(), wrong.orElse(""));
        return true;
    }

    private static Optional<String> whole(Film film, String sum) {
        return sum.equals(film.whole()) || sum.equals(film.filled()) ? Optional.empty() : Optional.of(film.pictures().size()
                + " pictures of checksum " + film.whole() + ", not " + sum);
    }

    /** States that a harmful stream ends with its pictures or a failure that names the stream. */
    static void survive(CaseRun run, String name, Path directory) throws Exception {
        Path file;
        try {
            file = file(run, name, directory);
        } catch (IllegalStateException refused) {
            // what no tool puts into a container is handed over as it is
            file = Conformance.vector(name);
        }
        try (var reader = com.github.auties00.smalt.video.VideoReader.open(com.github.auties00.smalt.io.MediaSource.of(file))) {
            run.measure("pictures", Film.of(reader).pictures().size());
        } catch (MediaException refusal) {
            run.measure("refusal", refusal.toString());
        }
        run.expect("survives", true, "");
    }
}

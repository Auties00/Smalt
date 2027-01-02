package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * A few of the Argon streams, which use every syntax element of AV1. All of them have a test of their own ({@code Av1ArgonTest}),
 * which compares every checksum each night. These reach every branch of the decoder that 1,818 of them reached together (2027-01-01,
 * streams of up to 3 MB without large scale tiles), and go through the files, seeks and copies that the test leaves out.
 */
final class ArgonSet {
    private static final List<String> STREAMS = """
            profile0_core/test10101_6947_3480
            profile0_core/test10316_84
            profile0_core/test1209_5887_3232
            profile0_core/test1381_8678_6115
            profile0_core/test288
            profile0_stress/test12603
            profile0_stress/test61011
            profile1_core/test1555_2219_2
            profile1_core/test185_1297_7176
            profile1_core/test2997
            profile1_core/test5097_1260_4584
            profile1_core/test6918
            profile1_core/test7542_7594
            profile1_core/test7561_7616_7662
            profile1_core/test7598_7723_7706
            profile1_stress/test50429
            profile2_core/test12233_3378_15018
            profile2_core/test12879
            profile2_core/test13393_15303_3666
            profile2_core/test13515_11164
            profile2_core/test13842_13489
            profile2_core/test1488_15241_14537
            profile2_core/test15399_5160
            profile2_core/test15922_16038_15960
            profile2_core/test20032
            profile2_core/test7233_319_5836
            profile2_core/test9155
            profile2_core/test9313_6051_2410
            profile_switching/test5793_6069
            """.lines().toList();

    private static final String ROOT = "argon_coveragetool_av1_base_and_extended_profiles_v2.1/";

    private ArgonSet() {
        throw new AssertionError();
    }

    static List<Case<String>> cases() {
        return STREAMS.stream().map(name -> new Case<>("argon", name, name)).toList();
    }

    private static Path member(String name, String folder, String extension) throws IOException {
        var group = name.substring(0, name.indexOf('/'));
        return Conformance.archive("argon-av1-" + group).member(ROOT + group + "/" + folder + "/" + name.substring(group.length() + 1)
                + extension);
    }

    /** Puts a stream into Matroska with ffmpeg, as mkvmerge does not know the form of Annex B that most of them have. */
    static Optional<VideoRules.Contained> contained(CaseRun run, String name, Path directory) throws Exception {
        var file = directory.resolve("stream.mkv");
        Oracle.run(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(5), List.of("-v", "error", "-i", member(name, "streams", ".obu")
                .toString(), "-c", "copy", file.toString()));
        return Optional.ofNullable(VideoRules.show(run, file, "opens")).map(film -> new VideoRules.Contained(file, film));
    }

    /** States that the pictures are those of the suite, which writes those of every layer, where Smalt shows those of the highest. */
    static boolean judge(CaseRun run, String name, Film film) throws Exception {
        var sum = Files.readString(member(name, "md5_ref", ".md5")).strip().split("\\s+")[0];
        if (!sum.equals(film.whole())) {
            var layers = Layers.of(Files.readAllBytes(member(name, "streams", ".obu")), Files.readString(member(name, "ref_cmd", ".sh")).contains("--annexb"));
            run.measure("reference", "MD5 of all layers, " + layers.pictures().size() + " pictures");
            run.expect("reference.layers", sum.equals(layers.whole()), layers.pictures().size() + " pictures of all layers of checksum " + layers.whole()
                    + ", not " + sum);
            // what is shown is some of them, in their order: a moment that lacks the highest layer shows nothing, as in dav1d
            var at = 0;
            for (var picture : film.pictures()) {
                while (at < layers.pictures().size() && !layers.pictures().get(at).equals(picture.plain())) {
                    at++;
                }
                at++;
            }
            run.measure("pictures.shown", film.pictures().size());
            run.expect("reference.pictures", at <= layers.pictures().size(), "the " + film.pictures().size() + " pictures shown are not among the "
                    + layers.pictures().size() + " of all layers, in their order");
            return true;
        }
        run.measure("reference", "MD5 of all");
        run.checked("reference.pictures");
        return true;
    }
}

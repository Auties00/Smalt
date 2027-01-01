package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.container.packaging.PackagingOptions.Presentation;
import com.github.auties00.smalt.container.packaging.Rendition;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A presentation that cannot be cut as asked is refused with advice, and following the advice once packages it. The
 * distance between key frames is that of real encoders: x264 leaves up to 250 pictures.
 */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: the advice of a refusal")
class AdviceTest {
    /** Whole seconds: the times in a refusal have a fraction. */
    private static final Pattern SECONDS = Pattern.compile("(?<![\\d.])(\\d+) s\\b");

    /**
     * An input.
     *
     * @param keyFrames the times of the key frames, in seconds
     * @param options how it is packaged
     */
    private record Gaps(String keyFrames, PackagingOptions options) {
    }

    private static List<Case<Gaps>> cases() {
        var cases = new ArrayList<Case<Gaps>>();
        // the longest gap in seconds, and where it is
        var gaps = Map.of("short", "0,2,4,6,8,10,12,14,16", "gap-7.2", "0,2,9.2,12", "gap-8.4", "0,8.4", "gap-10",
                "0,10", "late-gap-12", "0,2,4,16");
        for (var gap : gaps.entrySet()) {
            for (var format : List.of("ts", "cmaf")) {
                var options = (format.equals("ts") ? PackagingOptions.hls() : PackagingOptions.hlsCmaf()).toBuilder()
                        .presentation(Presentation.LIVE).build();
                cases.add(new Case<>("hls/" + format, "live-" + gap.getKey(), new Gaps(gap.getValue(), options)));
            }
            cases.add(new Case<>("hls/ts", "declared-" + gap.getKey(), new Gaps(gap.getValue(), PackagingOptions.hls()
                    .toBuilder().segmentMicros(2_000_000).targetDuration(2).build())));
        }
        return cases;
    }

    @TestFactory
    @DisplayName("the target duration a refusal names is enough")
    Stream<DynamicTest> advice() throws Exception {
        return Check.of(AdviceTest.class).cases("advice", cases(), AdviceTest::judge);
    }

    private static void judge(Gaps gaps, CaseRun run) throws Exception {
        var input = Corpus.file(Content.both("mp4", 18, "-c:v", "libx264", "-preset", "veryfast", "-g", "1000",
                "-sc_threshold", "0", "-force_key_frames", gaps.keyFrames(), "-c:a", "aac"));
        var published = new Published();
        var refused = pack(input, gaps.options(), published);
        run.measure("refusal", refused);
        if (refused != null) {
            // the target in force is named too; a refusal may name no other, as the distance to a key frame that is not
            // there yet is not known
            var named = SECONDS.matcher(refused).results().mapToInt(match -> Integer.parseInt(match.group(1)))
                    .toArray();
            var target = Arrays.stream(named).max();
            run.expect("names", target.isPresent(), "the refusal does not name the target in force: " + refused);
            var advised = target.orElse(0);
            var inForce = gaps.options().targetDuration().orElse(6);
            run.measure("advised", advised);
            run.expect("higher", advised > inForce || named.length == 1, "the refusal advises what is in force: "
                    + refused);
            if (advised > inForce) {
                published = new Published();
                var again = pack(input, gaps.options().toBuilder().targetDuration(advised).build(), published);
                run.expect("enough", again == null, "\"" + refused + "\" is followed by \"" + again + "\"");
                refused = again;
            }
        }
        if (refused == null) {
            // what is packaged keeps the rule the refusal is about (RFC 8216 clause 4.3.3.1)
            var playlist = published.text(published.names().stream().filter(name -> name.matches("v.*m3u8")).findFirst()
                    .orElseThrow());
            var declared = Pattern.compile("#EXT-X-TARGETDURATION:(\\d+)").matcher(playlist);
            run.expect("declares", declared.find(), playlist);
            var segments = Pattern.compile("#EXTINF:([0-9.]+)").matcher(playlist);
            while (segments.find()) {
                run.expect("target", Math.round(Double.parseDouble(segments.group(1)))
                        <= Integer.parseInt(declared.group(1)), "a segment of " + segments.group(1)
                        + " s under a target of " + declared.group(1));
            }
        }
    }

    /** Packages a file, and returns the message of the refusal or {@code null}. */
    private static String pack(java.nio.file.Path input, PackagingOptions options, Published output) throws Exception {
        try (var source = MediaSource.of(input)) {
            Packager.pack(List.of(Rendition.of("v", source)), output, options);
            return null;
        } catch (MediaException.Unsupported refused) {
            return refused.getMessage();
        }
    }
}

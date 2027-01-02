package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

/** The hosted videos of other makers show the pictures of their set, from every place and on every way to them. */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Hosted videos")
class HostedVideoTest {
    private static final Set<OutputContainer> MOVIES = EnumSet.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer
            .FRAGMENTED_MP4, OutputContainer.MATROSKA);

    @TestFactory
    @DisplayName("the streams of ITU-T H.264.1")
    Stream<DynamicTest> avc() throws Exception {
        return Check.of(HostedVideoTest.class).cases("video", StreamSet.cases("h264"), (archive, run) -> stream(run, archive));
    }

    @TestFactory
    @DisplayName("the streams of ITU-T H.265.1")
    Stream<DynamicTest> hevc() throws Exception {
        return Check.of(HostedVideoTest.class).cases("video", StreamSet.cases("hevc"), (archive, run) -> stream(run, archive));
    }

    /** The containers of WebM's codecs; Matroska holds them all. */
    private static final Set<OutputContainer> OPEN = EnumSet.of(OutputContainer.MATROSKA, OutputContainer.WEBM);

    /** Those that have a form for some of them. */
    private static final Set<OutputContainer> FEW = EnumSet.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer
            .FRAGMENTED_MP4, OutputContainer.MPEG_TS, OutputContainer.OGG);

    private static final Set<OutputContainer> ANY = EnumSet.allOf(OutputContainer.class);

    /** What is done with a directory of its own. */
    private interface Body {
        void run(Path directory) throws Exception;
    }

    private static void within(Body body) throws Exception {
        var directory = Files.createTempDirectory(Scratch.directory("hosted"), "video");
        try {
            body.run(directory);
        } finally {
            try (var files = Files.list(directory)) {
                for (var left : files.toList()) {
                    Files.delete(left);
                }
            }
            Files.delete(directory);
        }
    }

    @TestFactory
    @DisplayName("the streams of libvpx, libaom and dav1d")
    Stream<DynamicTest> vectors() throws Exception {
        return Check.of(HostedVideoTest.class).cases("video", VectorSet.cases(), (name, run) -> within(directory -> {
            var contained = VectorSet.contained(run, name, directory);
            if (contained.isEmpty()) {
                return;
            }
            var file = contained.get().file();
            var film = contained.get().film();
            var judged = VectorSet.judge(run, name, film);
            // a film is held to its checksum whole, and only its beginning is shown in every way
            var part = FileSet.shortened(run, file, FileSet.stream(file, "V:0"), directory);
            if (!part.equals(file)) {
                file = part;
                film = VideoRules.show(run, part, "opens");
                if (film == null) {
                    return;
                }
            }
            var shown = VideoRules.judge(run, file, film, !judged);
            VideoRules.everywhere(run, file, film, OPEN, FEW, directory);
            Skip.unless(judged || shown, "input:no-judge", "the set has no pictures of the stream, and ffmpeg does not show it");
        }));
    }

    @TestFactory
    @DisplayName("the Argon streams that together reach what all of them reach")
    Stream<DynamicTest> argon() throws Exception {
        return Check.of(HostedVideoTest.class).cases("video", ArgonSet.cases(), (name, run) -> within(directory -> {
            var contained = ArgonSet.contained(run, name, directory);
            if (contained.isEmpty()) {
                return;
            }
            var file = contained.get().file();
            var film = contained.get().film();
            var judged = ArgonSet.judge(run, name, film);
            var shown = VideoRules.judge(run, file, film, !judged);
            VideoRules.everywhere(run, file, film, OPEN, FEW, directory);
            Skip.unless(judged || shown, "input:no-judge", "a stream with layers, which ffmpeg does not show");
        }));
    }

    @TestFactory
    @DisplayName("streams made to harm a decoder end with pictures or a failure")
    Stream<DynamicTest> harmful() throws Exception {
        return Check.of(HostedVideoTest.class).cases("video", VectorSet.harmful(), (name, run) -> within(directory -> VectorSet
                .survive(run, name, directory)));
    }

    @TestFactory
    @DisplayName("the videos in files of other makers")
    Stream<DynamicTest> files() throws Exception {
        return Check.of(HostedVideoTest.class).cases("video", FileSet.cases(), (name, run) -> within(directory -> FileSet.video(run,
                name, directory, ANY)));
    }

    private static void stream(CaseRun run, String archive) throws Exception {
        within(directory -> {
            var contained = VideoRules.contained(run, StreamSet.stream(archive, directory), directory);
            if (contained.isEmpty()) {
                return;
            }
            var file = contained.get().file();
            var film = contained.get().film();
            var seen = film;
            if (archive.matches(".*-(Bitdepth_[AB]_RExt|TSUNEQBD).*")) {
                // 12 bits of light and 8 of color, or the other way round, or 10 and 9, which Smalt gives in the 12 bits of its picture
                try (var reader = VideoReader.open(MediaSource.of(file), VideoDecoderOptions.builder().highBitDepth(true)
                        .build())) {
                    seen = Film.of(reader, archive.contains("-TSUNEQBD") ? 1 : archive.contains("-Bitdepth_A_RExt") ? 4 : -4);
                }
            }
            var judged = StreamSet.judge(run, archive, seen);
            if (judged && VideoRules.packets(run, file).size() == 3 * film.pictures().size()) {
                // three packets for each picture: mkvmerge takes the three color planes of an access unit, coded apart, for pictures, and no
                // other tool here takes such a stream; the pictures are judged, but seeks, times and copies of such a file say nothing
                run.measure("not-tested", "seeks, times, ways and copies: no tool here puts color planes coded apart into a file");
                return;
            }
            var shown = VideoRules.judge(run, file, film, !judged);
            VideoRules.everywhere(run, file, film, MOVIES, Set.of(OutputContainer.MPEG_TS), directory);
            Skip.unless(judged || shown, "input:no-judge", "the archive has no pictures, and ffmpeg does not show the stream");
        });
    }
}

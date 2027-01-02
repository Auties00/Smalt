package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Covers that a copy keeps the names, languages and tags of its tracks, as the tools of others read them. */
@DisplayName("track tags in copies")
class TrackTagsCopyTest {
    private static final List<OutputContainer> TARGETS = List.of(OutputContainer.MATROSKA, OutputContainer.MP4,
            OutputContainer.MOV, OutputContainer.FRAGMENTED_MP4, OutputContainer.MPEG_TS);

    static Stream<Arguments> pairs() {
        return Stream.of(OutputContainer.MATROSKA, OutputContainer.MP4, OutputContainer.MOV, OutputContainer.FRAGMENTED_MP4)
                .flatMap(from -> TARGETS.stream().map(to -> Arguments.of(from, to)));
    }

    private static byte[] copy(byte[] file, OutputContainer container) throws Exception {
        return copy(MediaSource.of(file), container);
    }

    private static byte[] copy(MediaSource source, OutputContainer container) throws Exception {
        var sink = MediaSink.memory();
        Transcoder.transcode(source, sink, TranscodeOptions.remux(container));
        return sink.toByteArray();
    }

    private static String told(String tool, List<String> arguments, Path file) throws Exception {
        var all = new ArrayList<>(arguments);
        all.add(file.toString());
        return new String(Oracle.run(tool, Duration.ofMinutes(1), null, all), StandardCharsets.UTF_8);
    }

    private static void assertTold(String tool, String output, String... values) {
        for (var value : values) {
            assertTrue(output.contains(value), tool + " does not tell " + value + ":\n" + output);
        }
    }

    @ParameterizedTest(name = "{0} to {1}")
    @MethodSource("pairs")
    @DisplayName("keep the name, the language, the artist and the album")
    void kept(OutputContainer from, OutputContainer to) throws Exception {
        var input = Fixtures.read(Fixtures.ffmpeg("mkv", List.of("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=25", "-f",
                "lavfi", "-i", "sine=sample_rate=48000"), List.of("-t", "1", "-c:v", "libx264", "-c:a", "aac",
                "-metadata:s:v:0", "title=Front", "-metadata:s:v:0", "language=jpn", "-metadata:s:a:0", "title=Remarks",
                "-metadata:s:a:0", "language=ita", "-metadata:s:a:0", "artist=Anna", "-metadata:s:a:0", "album=Blue")));
        // the file of the other container is made by a copy, whose tags the same test checks as a target
        var file = from == OutputContainer.MATROSKA ? input : copy(input, from);
        check(from, to, "file", copy(MediaSource.of(file), to));
        // the tags of a file that is not at hand come from its demuxer and not from the file itself
        check(from, to, "stream", copy(MediaSource.of(new java.io.ByteArrayInputStream(file), -1), to));
        check(from, to, "remote", copy(new MediaSource() {
            @Override
            public long size() {
                return file.length;
            }

            @Override
            public int read(long position, byte[] buffer, int offset, int length) {
                if (position >= file.length) {
                    return length == 0 ? 0 : -1;
                }
                var count = (int) Math.min(length, file.length - position);
                System.arraycopy(file, (int) position, buffer, offset, count);
                return count;
            }

            @Override
            public void close() {
            }
        }, to));
    }

    private static void check(OutputContainer from, OutputContainer to, String way, byte[] copy) throws Exception {
        var stream = to == OutputContainer.MPEG_TS;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(copy))) {
            var tracks = demuxer.tracks();
            for (var index = 0; index < 2; index++) {
                var metadata = demuxer.trackMetadata(tracks.get(index).id());
                assertEquals(index == 0 ? "jpn" : "ita", tracks.get(index).language().orElse(null));
                assertEquals(index == 0 ? "Front" : "Remarks", metadata.get("title"));
                assertEquals(index == 0 || stream ? null : "Anna", metadata.entrySet().stream()
                        .filter(entry -> entry.getKey().equalsIgnoreCase("artist")).map(java.util.Map.Entry::getValue)
                        .findFirst().orElse(null));
            }
        }
        var file = MuxSupport.save("tags-" + from + "-" + to + "-" + way + "." + to.extension(), copy);
        var probe = told("ffprobe", List.of("-v", "error", "-show_entries", "stream_tags", "-of", "compact"), file);
        assertTold("ffprobe", probe, "language=jpn", "language=ita");
        if (stream) {
            // a transport stream has no field for the rest, and ffprobe does not read the component name
            return;
        }
        assertTold("ffprobe", probe, "=Anna", "=Blue");
        if (Oracle.find("exiftool").isPresent()) {
            assertTold("exiftool", told("exiftool", List.of("-a", "-s"), file), "Front", "Remarks", "jpn", "ita", "Anna",
                    "Blue");
        }
        if (to == OutputContainer.MATROSKA && Oracle.find("mkvmerge").isPresent()) {
            assertTold("mkvmerge", told("mkvmerge", List.of("-J"), file), "\"track_name\": \"Front\"",
                    "\"track_name\": \"Remarks\"", "\"language\": \"jpn\"", "\"language\": \"ita\"");
        }
    }
}

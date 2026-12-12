package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.TsDescriptors;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.TrackDisposition;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers the hearing-impaired disposition {@link TsDemuxer} reads from the DVB subtitling and teletext descriptors
 * (ETSI EN 300 468 clauses 6.2.41 and 6.2.43): the {@code subtitling_type} of the subtitles for the hard of hearing
 * (Table 26), checked with ffprobe, and the {@code teletext_type} of a subtitle page for hearing impaired people
 * (Table 94), checked against the descriptor bytes of broadcast captures.
 */
@DisplayName("MPEG-TS subtitle dispositions")
class TsDispositionTest {
    /** Returns the PIDs ffprobe gives the hearing-impaired disposition, and those it does not. */
    private static Map<Integer, Boolean> ffprobeHearingImpaired(Path file) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_entries", "stream=id:stream_disposition=hearing_impaired", "-of", "csv=p=0", file.toString())),
                StandardCharsets.UTF_8);
        var result = new HashMap<Integer, Boolean>();
        for (var line : output.split("\r?\n")) {
            var fields = line.split(",");
            if (fields.length == 2) {
                result.put(Integer.decode(fields[0]), fields[1].equals("1"));
            }
        }
        return result;
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"smalt-dvbsub-hard-of-hearing.ts, true", "fate-sub-dvbsubtest_filter.ts, false"})
    @DisplayName("DVB subtitles for the hard of hearing are hearing impaired, as ffprobe reads them")
    void dvbSubtitles(String vector, boolean hardOfHearing) throws IOException, MediaException, InterruptedException {
        // the generated stream is the FATE sample with its subtitling_type 0x10 moved to 0x20
        var file = Conformance.vector(vector);
        var probed = ffprobeHearingImpaired(file);
        try (var demuxer = new TsDemuxer(MediaSource.of(file))) {
            var subtitles = demuxer.tracks().stream().filter(track -> track.codec() == Codec.DVB_SUBTITLE)
                    .findFirst().orElseThrow();
            assertEquals(hardOfHearing, probed.get(subtitles.id()));
            assertEquals(hardOfHearing ? Set.of(TrackDisposition.HEARING_IMPAIRED) : Set.of(),
                    demuxer.trackDisposition(subtitles.id()));
            for (var track : demuxer.tracks()) {
                if (track != subtitles) {
                    assertEquals(Set.of(), demuxer.trackDisposition(track.id()));
                    assertEquals(false, probed.get(track.id()));
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            // 56 0a 'fra' 28 88 'fra' 10 89: teletext_type 5 (page 888 for the hearing impaired), then 2
            "tsduck-test-012.ts, 1068, true",
            // 56 05 'rus' 29 00: teletext_type 5, magazine 1, page 00
            "tsduck-test-013.ts, 1064, true",
            // 56 05 'rus' 09 00: teletext_type 1, the initial page
            "tsduck-test-150.ts, 1034, false"})
    @DisplayName("a teletext subtitle page for hearing impaired people is hearing impaired, other pages are not")
    void teletext(String vector, int pid, boolean hearingImpaired) throws IOException, MediaException,
            InterruptedException {
        try (var demuxer = new TsDemuxer(MediaSource.of(Conformance.vector(vector)))) {
            var teletext = demuxer.tracks().stream().filter(track -> track.id() == pid).findFirst().orElseThrow();
            assertEquals(Codec.DVB_TELETEXT, teletext.codec());
            assertEquals(hearingImpaired ? Set.of(TrackDisposition.HEARING_IMPAIRED) : Set.of(),
                    demuxer.trackDisposition(pid));
        }
    }

    @Test
    @DisplayName("the tag editor reports the disposition of a subtitle track for the hard of hearing")
    void tagEditor() throws IOException, MediaException, InterruptedException {
        var tags = TagEditor.read(Conformance.vector("smalt-dvbsub-hard-of-hearing.ts"));
        assertEquals(1, tags.tracks().stream()
                .filter(track -> track.disposition().contains(TrackDisposition.HEARING_IMPAIRED)).count());
    }

    @Test
    @DisplayName("reads the first entry of a descriptor: subtitling types 0x20 to 0x25, teletext type 5")
    void descriptorEntries() {
        for (var type = 0; type < 0x100; type++) {
            var body = new byte[]{'e', 'n', 'g', (byte) type, 0, 1, 0, 1};
            var expected = type >= 0x20 && type <= 0x25 ? Set.of(TrackDisposition.HEARING_IMPAIRED) : Set.of();
            assertEquals(expected, TsDescriptors.subtitlingDispositions(body), "subtitling_type " + type);
        }
        for (var type = 0; type < 0x20; type++) {
            var body = new byte[]{'e', 'n', 'g', (byte) (type << 3 | 7), (byte) 0x88};
            var expected = type == 5 ? Set.of(TrackDisposition.HEARING_IMPAIRED) : Set.of();
            assertEquals(expected, TsDescriptors.teletextDispositions(body), "teletext_type " + type);
        }
        // only the first entry counts
        assertEquals(Set.of(), TsDescriptors.subtitlingDispositions(new byte[]{'e', 'n', 'g', 0x10, 0, 1, 0, 1,
                'e', 'n', 'g', 0x20, 0, 2, 0, 2}));
        assertEquals(Set.of(), TsDescriptors.subtitlingDispositions(null));
        assertEquals(Set.of(), TsDescriptors.subtitlingDispositions(new byte[]{'e', 'n', 'g'}));
        assertEquals(Set.of(), TsDescriptors.teletextDispositions(new byte[0]));
    }
}

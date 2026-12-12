package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes the cross-format keys of the vocabulary that describe the work, the release and the people behind them (mood,
 * key, original release, credits, label and catalog, work and movement, web pages, play count) through every tag
 * format, and checks the native names each format stores them under (the Picard and Matroska tag mappings), the
 * values exiftool and ffprobe read back, the agreement of {@code Media.probe}, and that the media packets do not
 * change.
 */
@DisplayName("Extended tag vocabulary")
class ExtendedVocabularyTest {
    /** The value written for each tag. */
    static final Map<StandardTag, String> VALUES = values();

    private static Map<StandardTag, String> values() {
        var values = new LinkedHashMap<StandardTag, String>();
        values.put(StandardTag.MOOD, "Calm");
        values.put(StandardTag.INITIAL_KEY, "F#m");
        values.put(StandardTag.ORIGINAL_DATE, "1999-05-01");
        values.put(StandardTag.ORIGINAL_ARTIST, "Original Artist");
        values.put(StandardTag.ORIGINAL_ALBUM, "Original Album");
        values.put(StandardTag.ORIGINAL_LYRICIST, "Original Lyricist");
        values.put(StandardTag.SUBTITLE, "Live at Home");
        values.put(StandardTag.DISC_SUBTITLE, "Bonus Disc");
        values.put(StandardTag.REMIXER, "Remix Person");
        values.put(StandardTag.ARRANGER, "Arranger Person");
        values.put(StandardTag.ENGINEER, "Engineer Person");
        values.put(StandardTag.PRODUCER, "Producer Person");
        values.put(StandardTag.MIXER, "Mixer Person");
        values.put(StandardTag.DJ_MIXER, "DJ Person");
        values.put(StandardTag.WRITER, "Writer Person");
        values.put(StandardTag.DIRECTOR, "Director Person");
        values.put(StandardTag.CATALOG_NUMBER, "CAT-042");
        values.put(StandardTag.BARCODE, "0123456789012");
        values.put(StandardTag.ASIN, "B000002UAL");
        values.put(StandardTag.MEDIA, "Digital Media");
        values.put(StandardTag.RELEASE_COUNTRY, "GB");
        values.put(StandardTag.RELEASE_STATUS, "official");
        values.put(StandardTag.RELEASE_TYPE, "album");
        values.put(StandardTag.SCRIPT, "Latn");
        values.put(StandardTag.WORK, "Symphony No. 5");
        values.put(StandardTag.MOVEMENT_NAME, "Allegro con brio");
        values.put(StandardTag.MOVEMENT_NUMBER, "1");
        values.put(StandardTag.MOVEMENT_TOTAL, "4");
        values.put(StandardTag.SHOW_MOVEMENT, "1");
        values.put(StandardTag.WEBSITE, "https://example.org/artist");
        values.put(StandardTag.LICENSE, "https://creativecommons.org/licenses/by/4.0/");
        values.put(StandardTag.PLAY_COUNT, "42");
        values.put(StandardTag.ACOUSTID_ID, "a1b2c3d4-0000-4000-8000-000000000001");
        return values;
    }

    static MediaTags sample() {
        var builder = MediaTags.builder().set(StandardTag.TITLE, "Extended").set(StandardTag.ARTIST, "Artist");
        VALUES.forEach((tag, value) -> builder.set(tag, value));
        return builder.build();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.github.auties00.smalt.metadata.TagVocabularyTest#containers")
    @DisplayName("writes the vocabulary, reads it back, agrees with Media.probe and keeps the packets")
    void roundTrip(TagVocabularyTest.Case container, @TempDir Path directory) throws IOException, MediaException,
            InterruptedException {
        var file = TagFixtures.copy(container.file(), directory);
        var before = TagFixtures.packetHash(file);
        TagEditor.write(file, sample());
        assertEquals(before, TagFixtures.packetHash(file), "packets changed");
        var read = TagEditor.read(file);
        var probed = Media.probe(MediaSource.of(Fixtures.read(file))).tags();
        for (var entry : VALUES.entrySet()) {
            assertEquals(List.of(entry.getValue()), read.getAll(entry.getKey()), entry.getKey() + " in " + read);
            assertEquals(entry.getValue(), probed.get(entry.getKey().key()), entry.getKey() + " in " + probed);
        }
        TagEditor.write(file, read);
        assertEquals(TagWriteResult.UNCHANGED, TagEditor.write(file, TagEditor.read(file)));
        Oracle.assertDecodesCleanly(file);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.github.auties00.smalt.metadata.TagVocabularyTest#containers")
    @DisplayName("stores every tag under the native name of its format")
    void nativeNames(TagVocabularyTest.Case container, @TempDir Path directory) throws Exception {
        var file = TagFixtures.copy(container.file(), directory);
        TagEditor.write(file, sample());
        var text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        var version3 = container.name().equals("mp3 id3v2.3");
        var names = switch (container.family()) {
            case ID3 -> version3
                    ? List.of("TXXX", "MOOD", "TKEY", "ORIGINALDATE", "TOPE", "TOAL", "TOLY", "TIT3", "DISCSUBTITLE",
                    "TPE4", "IPLS", "arranger", "engineer", "producer", "mix", "DJ-mix", "TMED", "MVNM", "MVIN", "PCNT",
                    "WOAR", "WCOP", "CATALOGNUMBER", "BARCODE", "MusicBrainz Album Type", "Acoustid Id", "WORK")
                    : List.of("TMOO", "TKEY", "TDOR", "TOPE", "TOAL", "TOLY", "TIT3", "TSST", "TPE4", "TIPL",
                    "arranger", "engineer", "producer", "mix", "DJ-mix", "TMED", "MVNM", "MVIN", "PCNT", "WOAR", "WCOP",
                    "CATALOGNUMBER", "BARCODE", "MusicBrainz Album Type", "Acoustid Id", "WORK");
            case VORBIS -> List.of("MOOD=", "KEY=", "ORIGINALDATE=", "ORIGINALARTIST=", "SUBTITLE=", "DISCSUBTITLE=",
                    "REMIXER=", "ARRANGER=", "ENGINEER=", "PRODUCER=", "MIXER=", "DJMIXER=", "CATALOGNUMBER=",
                    "BARCODE=", "MEDIA=", "RELEASECOUNTRY=", "RELEASESTATUS=", "RELEASETYPE=", "WORK=",
                    "MOVEMENTNAME=", "MOVEMENT=", "MOVEMENTTOTAL=", "WEBSITE=", "LICENSE=", "ACOUSTID_ID=");
            case MP4 -> List.of("\u00A9wrk", "\u00A9mvn", "\u00A9mvi", "\u00A9mvc", "shwm", "\u00A9dir", "initialkey",
                    "MOOD", "ORIGINALDATE", "CATALOGNUMBER", "MusicBrainz Album Release Country",
                    "MusicBrainz Album Status", "Acoustid Id", "REMIXER", "DJMIXER");
            case MATROSKA -> List.of("ORIGINAL", "DATE_RELEASED", "INITIAL_KEY", "SOUND_ENGINEER", "REMIXED_BY",
                    "MIXED_BY", "WRITTEN_BY", "CATALOG_NUMBER", "ORIGINAL_MEDIA_TYPE", "PLAY_COUNTER", "URL",
                    "MOVEMENT_NAME", "DISC_SUBTITLE");
        };
        for (var name : names) {
            assertTrue(text.contains(name), name + " missing from " + container);
        }
        if (container.family() == TagVocabularyTest.Family.ID3) {
            for (var unwanted : version3 ? List.of("TMOO", "TSST", "TDOR", "TIPL") : List.of("IPLS", "TORY")) {
                assertFalse(text.contains(unwanted), unwanted + " in " + container);
            }
        }
        if (container.family() == TagVocabularyTest.Family.MP4) {
            // the movement number and count are 16-bit integers (type 21), not text
            var bytes = Files.readAllBytes(file);
            var at = TagVocabularyTest.indexOf(bytes, "\u00A9mvi".getBytes(StandardCharsets.ISO_8859_1));
            assertTrue(at > 0, "no \u00A9mvi atom");
            assertEquals("data", new String(bytes, at + 8, 4, StandardCharsets.ISO_8859_1));
            assertEquals(21, bytes[at + 15], "the type indicator of a signed integer");
            assertEquals(1, ((bytes[at + 20] & 0xFF) << 8) | (bytes[at + 21] & 0xFF));
        }
    }

    @ParameterizedTest(name = "version 2.{0}")
    @CsvSource({"4", "3"})
    @DisplayName("writes ID3v2 frames exiftool names as the tags they are")
    void exiftoolReadsId3(String version, @TempDir Path directory) throws IOException, MediaException,
            InterruptedException {
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var file = TagFixtures.copy(TagFixtures.audio("mp3", List.of("-c:a", "libmp3lame", "-b:a", "64k",
                "-id3v2_version", version)), directory);
        TagEditor.write(file, sample(), TagWriteOptions.builder().id3Version(version.equals("3")
                ? TagWriteOptions.Id3Version.V2_3 : TagWriteOptions.Id3Version.V2_4).build());
        var json = exiftool(file, "-ID3:all");
        var expected = new LinkedHashMap<String, String>();
        expected.put("InitialKey", "F#m");
        expected.put("OriginalArtist", "Original Artist");
        expected.put("OriginalAlbum", "Original Album");
        expected.put("OriginalLyricist", "Original Lyricist");
        expected.put("Subtitle", "Live at Home");
        expected.put("InterpretedBy", "Remix Person");
        expected.put("Media", "Digital Media");
        expected.put("MovementName", "Allegro con brio");
        expected.put("MovementNumber", "1/4");
        expected.put("ArtistURL", "https://example.org/artist");
        expected.put("CopyrightURL", "https://creativecommons.org/licenses/by/4.0/");
        expected.put("Catalognumber", "CAT-042");
        expected.put("MusicBrainzAlbumType", "album");
        expected.put("InvolvedPeople", "arranger/Arranger Person/engineer/Engineer Person/producer/Producer Person"
                + "/mix/Mixer Person/DJ-mix/DJ Person");
        if (version.equals("4")) {
            expected.put("Mood", "Calm");
            expected.put("SetSubtitle", "Bonus Disc");
            expected.put("OriginalReleaseTime", "1999:05:01");
        } else {
            // the user text frames of version 2.3, which exiftool names by their description
            expected.put("Mood", "Calm");
            expected.put("Discsubtitle", "Bonus Disc");
            expected.put("Originaldate", "1999-05-01");
        }
        for (var entry : expected.entrySet()) {
            assertTrue(json.contains("\"" + entry.getKey() + "\": \"" + entry.getValue() + "\""), entry + " in " + json);
        }
        assertTrue(json.contains("\"PlayCounter\": 42"), json);
    }

    @Test
    @DisplayName("writes MP4 atoms exiftool names as the tags they are")
    void exiftoolReadsMp4(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var file = TagFixtures.copy(TagFixtures.audio("m4a", List.of("-c:a", "aac", "-b:a", "64k")), directory);
        TagEditor.write(file, sample());
        var json = exiftool(file, "-ItemList:all");
        var expected = new LinkedHashMap<String, String>();
        expected.put("Work", "\"Symphony No. 5\"");
        expected.put("MovementName", "\"Allegro con brio\"");
        expected.put("MovementNumber", "1");
        expected.put("MovementCount", "4");
        expected.put("ShowMovement", "1");
        expected.put("Director", "\"Director Person\"");
        for (var entry : expected.entrySet()) {
            assertTrue(json.contains("\"" + entry.getKey() + "\": " + entry.getValue()), entry + " in " + json);
        }
        var freeform = exiftool(file, "-UserData:all", "-ItemList:all", "-QuickTime:all");
        for (var value : List.of("Calm", "F#m", "CAT-042", "GB", "a1b2c3d4-0000-4000-8000-000000000001")) {
            assertTrue(freeform.contains("\"" + value + "\""), value + " in " + freeform);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.github.auties00.smalt.metadata.TagVocabularyTest#containers")
    @DisplayName("writes text values ffprobe reads back")
    void ffprobeReads(TagVocabularyTest.Case container, @TempDir Path directory) throws IOException, MediaException,
            InterruptedException {
        var file = TagFixtures.copy(container.file(), directory);
        TagEditor.write(file, sample());
        var probe = TagFixtures.ffprobe(file);
        var values = probe.entrySet().stream().filter(entry -> entry.getKey().contains(".tags."))
                .map(Map.Entry::getValue).toList();
        for (var entry : VALUES.entrySet()) {
            if (!readByFfmpeg(container.family(), entry.getKey())) {
                continue;
            }
            assertTrue(values.contains(entry.getValue()), entry.getKey() + " missing from " + probe);
        }
    }

    /**
     * Returns whether ffmpeg reports a tag of a family: its ID3v2 reader skips URL frames, the play counter and the
     * involved people list but the first role, and the movement frames, which are no text frames of the
     * specification; its MP4 reader reads no integer atom and no {@code \u00A9wrk}, {@code \u00A9mvn} or
     * {@code \u00A9dir} atom.
     */
    private static boolean readByFfmpeg(TagVocabularyTest.Family family, StandardTag tag) {
        return switch (family) {
            case ID3 -> switch (tag) {
                case WEBSITE, LICENSE, PLAY_COUNT, ARRANGER, ENGINEER, PRODUCER, MIXER, DJ_MIXER, MOVEMENT_NAME,
                     MOVEMENT_NUMBER, MOVEMENT_TOTAL -> false;
                default -> true;
            };
            case MP4 -> switch (tag) {
                case MOVEMENT_NUMBER, MOVEMENT_TOTAL, SHOW_MOVEMENT, WORK, MOVEMENT_NAME, DIRECTOR -> false;
                default -> true;
            };
            case VORBIS, MATROSKA -> true;
        };
    }

    private static String exiftool(Path file, String... groups) throws IOException {
        var arguments = new java.util.ArrayList<>(List.of("-j", "-n"));
        arguments.addAll(List.of(groups));
        arguments.add(file.toString());
        return new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), arguments), StandardCharsets.UTF_8);
    }
}

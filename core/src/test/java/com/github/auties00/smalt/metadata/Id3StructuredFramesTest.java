package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.loudness.ReplayGain;
import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.github.auties00.smalt.metadata.TagVocabularyTest.concat;
import static com.github.auties00.smalt.metadata.TagVocabularyTest.frame;
import static com.github.auties00.smalt.metadata.TagVocabularyTest.id3;
import static com.github.auties00.smalt.metadata.TagVocabularyTest.indexOf;
import static com.github.auties00.smalt.metadata.TagVocabularyTest.latin;
import static com.github.auties00.smalt.metadata.TagVocabularyTest.plainMp3;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the structured ID3v2 frames (ID3v2.4 native frames sections 4.2.2, 4.3.2, 4.9, 4.10, 4.11, 4.15, 4.16 and
 * the ID3v2.3 {@code IPLS} frame) on frames built from the specification: what each one reads as, what a rewrite
 * writes and keeps, and what exiftool, an independent ID3 reader, reads back from both.
 */
@DisplayName("Structured ID3v2 frames")
class Id3StructuredFramesTest {
    /** The LRC text of the synchronized lyrics of {@link #specFrames()}. */
    static final String LRC = "[00:01.000]Hel<00:01.500>lo\n[00:03.000]World";

    /** The data of the encapsulated object of {@link #specFrames()}. */
    static final byte[] OBJECT = {1, 2, 3, (byte) 0xFF, 0};

    /** Frames built from the ID3v2.4 specification, one of each structured kind. */
    static byte[] specFrames() {
        return concat(
                frame("TIT2", latin("\u0000Structured")),
                frame("TIPL", latin("\u0000arranger\u0000Arr Person\u0000producer\u0000Prod Person\u0000mastering"
                        + "\u0000Master Person")),
                frame("TMCL", latin("\u0000guitar\u0000Gui Tarist")),
                frame("SYLT", concat(latin("\u0000eng\u0002\u0001Karaoke\u0000Hel\u0000"), u32(1000), latin("lo\u0000"),
                        u32(1500), latin("\nWorld\u0000"), u32(3000))),
                frame("PCNT", u32(42)),
                frame("WXXX", latin("\u0000Shop\u0000http://example.org/shop")),
                frame("GEOB", concat(latin("\u0000application/octet-stream\u0000data.bin\u0000A blob\u0000"), OBJECT)),
                frame("COMM", latin("\u0000deuSource\u0000Ein Kommentar")),
                frame("USLT", latin("\u0000fraVerse\u0000Des paroles")),
                frame("MVIN", latin("\u00002/4")),
                frame("MVNM", latin("\u0000Allegro")));
    }

    @Test
    @DisplayName("reads every structured frame as the tags it holds, as exiftool reads the same frames")
    void readsSpecFrames(@TempDir Path directory) throws Exception {
        var file = directory.resolve("structured.mp3");
        Files.write(file, concat(id3(specFrames()), plainMp3()));
        var read = TagEditor.read(file);
        assertEquals(List.of("Arr Person"), read.getAll(StandardTag.ARRANGER));
        assertEquals(List.of("Prod Person"), read.getAll(StandardTag.PRODUCER));
        assertEquals(List.of("Master Person"), read.getAll("involved_people:mastering"));
        assertEquals(List.of("Gui Tarist"), read.getAll("performer:guitar"));
        assertEquals(List.of(LRC), read.getAll("synced_lyrics:Karaoke"));
        assertEquals("42", read.get(StandardTag.PLAY_COUNT).orElseThrow());
        assertEquals("http://example.org/shop", read.get("WXXX:Shop").orElseThrow());
        assertEquals("Ein Kommentar", read.get("comment:Source").orElseThrow());
        assertEquals("Des paroles", read.get("lyrics:Verse").orElseThrow());
        assertEquals("2", read.get(StandardTag.MOVEMENT_NUMBER).orElseThrow());
        assertEquals("4", read.get(StandardTag.MOVEMENT_TOTAL).orElseThrow());
        assertEquals("Allegro", read.get(StandardTag.MOVEMENT_NAME).orElseThrow());
        assertEquals(List.of(Attachment.of("data.bin", "application/octet-stream", "A blob", OBJECT)),
                read.attachments());
        var probed = Media.probe(MediaSource.of(Files.readAllBytes(file))).tags();
        assertEquals("Arr Person", probed.get("arranger"));
        assertEquals("Gui Tarist", probed.get("performer:guitar"));
        assertEquals("42", probed.get("play_count"));
        assertEquals("2", probed.get("movement_number"));

        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var json = exiftool(file);
        assertTrue(json.contains("\"InvolvedPeople\": \"arranger/Arr Person/producer/Prod Person/mastering/Master Person\""),
                json);
        assertTrue(json.contains("\"MusicianCredits\": \"guitar/Gui Tarist\""), json);
        assertTrue(json.contains("\"SynchronizedLyricsText\": [\"[1.000]Hel\",\"[1.500]lo\",\"[3.000]\\nWorld\"]"),
                json);
        assertTrue(json.contains("\"PlayCounter\": 42"), json);
        assertTrue(json.contains("\"Shop_URL\": \"http://example.org/shop\""), json);
        assertTrue(json.contains("\"GEOB-File\": \"data.bin\""), json);
        assertTrue(json.contains("\"Comment-deu\": \"(Source) Ein Kommentar\""), json);
        assertTrue(json.contains("\"MovementNumber\": \"2/4\""), json);
    }

    @ParameterizedTest(name = "version 2.{0}")
    @CsvSource({"4", "3"})
    @DisplayName("writes the structured frames exiftool reads back")
    void exiftoolReadsWritten(int version, @TempDir Path directory) throws Exception {
        var file = directory.resolve("written.mp3");
        Files.write(file, plainMp3());
        var tags = MediaTags.builder()
                .set(StandardTag.TITLE, "Written")
                .set(StandardTag.PRODUCER, "Prod Person")
                .set("involved_people:mastering", "Master Person")
                .set("performer:guitar", "Gui Tarist")
                .set("synced_lyrics:Karaoke", LRC)
                .set(StandardTag.PLAY_COUNT, "4294967296")
                .set("WXXX:Shop", "http://example.org/shop")
                .set("comment:Source", "A described comment")
                .set("lyrics:Verse", "Described lyrics")
                .addAttachment(Attachment.of("data.bin", "application/octet-stream", "A blob", OBJECT))
                .build();
        TagEditor.write(file, tags, TagWriteOptions.builder().id3Version(version == 3 ? TagWriteOptions.Id3Version.V2_3
                : TagWriteOptions.Id3Version.V2_4).build());
        var read = TagEditor.read(file);
        for (var entry : tags.entries()) {
            if (version == 3 && entry.key().equals("involved_people:mastering")) {
                // version 2.3 has one list for credits and instruments: a role without a standard tag is a performer
                assertEquals(List.of(entry.value()), read.getAll("performer:mastering"));
                continue;
            }
            assertEquals(List.of(entry.value()), read.getAll(entry.key()), entry.key() + " in " + read);
        }
        assertEquals(tags.attachments(), read.attachments());
        assertEquals(TagWriteResult.UNCHANGED, TagEditor.write(file, read));

        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var json = exiftool(file);
        if (version == 4) {
            assertTrue(json.contains("\"InvolvedPeople\": \"producer/Prod Person/mastering/Master Person\""), json);
            assertTrue(json.contains("\"MusicianCredits\": \"guitar/Gui Tarist\""), json);
        } else {
            // version 2.3 has one list for both, read back with the instrument as a performer
            assertTrue(json.contains("\"InvolvedPeople\": \"producer/Prod Person/mastering/Master Person/guitar/Gui Tarist\""),
                    json);
            assertEquals(List.of("Gui Tarist"), read.getAll("performer:guitar"));
        }
        assertTrue(json.contains("\"SynchronizedLyricsText\": [\"[1.000]Hel\",\"[1.500]lo\",\"[3.000]\\nWorld\"]"),
                json);
        assertTrue(json.contains("\"SynchronizedLyricsDescription\": \"Karaoke\""), json);
        assertTrue(json.contains("\"PlayCounter\": 4294967296"), json);
        assertTrue(json.contains("\"Shop_URL\": \"http://example.org/shop\""), json);
        assertTrue(json.contains("\"GEOB-Mime\": \"application/octet-stream\""), json);
        assertTrue(json.contains("\"GEOB-File\": \"data.bin\""), json);
        assertTrue(json.contains("\"GEOB-Desc\": \"A blob\""), json);
        assertTrue(json.contains("\"Comment\": \"(Source) A described comment\""), json);
        var data = Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-b", "-GEOB-Data", file.toString()));
        assertArrayEquals(OBJECT, data);
    }

    @Test
    @DisplayName("keeps the language of a comment and of lyrics when their text changes")
    void keepsLanguage(@TempDir Path directory) throws Exception {
        var file = directory.resolve("languages.mp3");
        Files.write(file, concat(id3(specFrames()), plainMp3()));
        var read = TagEditor.read(file);
        TagEditor.write(file, read.toBuilder().set("comment:Source", "Neuer Kommentar").set("lyrics:Verse",
                "De nouvelles paroles").set("comment:New", "A new comment").build());
        var bytes = Files.readAllBytes(file);
        assertTrue(indexOf(bytes, latin("deuSource\u0000Neuer Kommentar")) > 0);
        assertTrue(indexOf(bytes, latin("fraVerse\u0000De nouvelles paroles")) > 0);
        assertTrue(indexOf(bytes, latin("engNew\u0000A new comment")) > 0, "a new key is written in English");
        assertTrue(indexOf(bytes, latin("Ein Kommentar")) < 0, "the frame the comment was read from is replaced");
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var json = exiftool(file);
        assertTrue(json.contains("\"Comment-deu\": \"(Source) Neuer Kommentar\""), json);
        assertTrue(json.contains("\"Lyrics-fra\": \"(Verse) De nouvelles paroles\""), json);
    }

    @Test
    @DisplayName("reads the first frame of a key and keeps the frames of the same key in other languages")
    void otherLanguages(@TempDir Path directory) throws Exception {
        var file = directory.resolve("translations.mp3");
        Files.write(file, concat(id3(concat(frame("COMM", latin("\u0000eng\u0000English")),
                frame("COMM", latin("\u0000deu\u0000Deutsch")))), plainMp3()));
        var read = TagEditor.read(file);
        assertEquals(List.of("English"), read.getAll(StandardTag.COMMENT));
        TagEditor.write(file, read.toBuilder().remove(StandardTag.COMMENT).set(StandardTag.TITLE, "T").build());
        var bytes = Files.readAllBytes(file);
        assertTrue(indexOf(bytes, latin("English")) < 0, "the removed comment is gone");
        assertTrue(indexOf(bytes, latin("deu\u0000Deutsch")) > 0, "the comment in another language stays");
        assertEquals(List.of("Deutsch"), TagEditor.read(file).getAll(StandardTag.COMMENT));
    }

    @Test
    @DisplayName("keeps the frames a tag cannot hold unchanged")
    void unrepresentable(@TempDir Path directory) throws Exception {
        var file = directory.resolve("opaque.mp3");
        // synchronized lyrics timed in MPEG frames (format 1), an object without file name, an odd people list
        var mpegFrames = frame("SYLT", concat(latin("\u0000eng\u0001\u0001\u0000Hel\u0000"), u32(38)));
        var nameless = frame("GEOB", concat(latin("\u0000application/octet-stream\u0000\u0000blob\u0000"), OBJECT));
        var odd = frame("TIPL", latin("\u0000producer\u0000Prod Person\u0000mastering"));
        Files.write(file, concat(id3(concat(mpegFrames, nameless, odd)), plainMp3()));
        var read = TagEditor.read(file);
        assertTrue(read.entries().isEmpty(), read.toString());
        assertTrue(read.attachments().isEmpty());
        TagEditor.write(file, read.toBuilder().set(StandardTag.TITLE, "Kept").build());
        var bytes = Files.readAllBytes(file);
        for (var kept : List.of(mpegFrames, nameless, odd)) {
            assertTrue(indexOf(bytes, kept) > 0, "frame lost: " + new String(kept, 0, 4, StandardCharsets.ISO_8859_1));
        }
    }

    @Test
    @DisplayName("reads the version 2.2 frames like their version 2.3 counterparts")
    void version22(@TempDir Path directory) throws Exception {
        var file = directory.resolve("v22.mp3");
        var frames = concat(frame22("TT2", latin("\u0000Old")), frame22("IPL", latin("\u0000producer\u0000Prod")),
                frame22("CNT", u32(7)), frame22("WXX", latin("\u0000\u0000http://example.org/")),
                frame22("SLT", concat(latin("\u0000eng\u0002\u0001\u0000Line\u0000"), u32(500))),
                frame22("TOR", latin("\u00001977")), frame22("TOA", latin("\u0000First Artist")),
                frame22("GEO", concat(latin("\u0000text/plain\u0000a.txt\u0000\u0000"), latin("hi"))));
        var header = new byte[]{'I', 'D', '3', 2, 0, 0, 0, 0, (byte) (frames.length >>> 7 & 0x7F),
                (byte) (frames.length & 0x7F)};
        Files.write(file, concat(header, frames, plainMp3()));
        var read = TagEditor.read(file);
        assertEquals("Prod", read.get(StandardTag.PRODUCER).orElseThrow());
        assertEquals("7", read.get(StandardTag.PLAY_COUNT).orElseThrow());
        assertEquals("http://example.org/", read.get("WXXX").orElseThrow());
        assertEquals("[00:00.500]Line", read.get(StandardTag.SYNCED_LYRICS).orElseThrow());
        assertEquals("1977", read.get(StandardTag.ORIGINAL_DATE).orElseThrow());
        assertEquals("First Artist", read.get(StandardTag.ORIGINAL_ARTIST).orElseThrow());
        assertEquals(List.of(Attachment.of("a.txt", "text/plain", "", latin("hi"))), read.attachments());
    }

    @Test
    @DisplayName("stores a version 2.3 original date as a TORY year, or a user text frame when longer")
    void originalDate23(@TempDir Path directory) throws Exception {
        var file = directory.resolve("original.mp3");
        Files.write(file, plainMp3());
        var options = TagWriteOptions.builder().id3Version(TagWriteOptions.Id3Version.V2_3).build();
        TagEditor.write(file, MediaTags.builder().set(StandardTag.ORIGINAL_DATE, "1977").build(), options);
        assertTrue(indexOf(Files.readAllBytes(file), latin("TORY")) > 0);
        assertEquals("1977", TagEditor.read(file).get(StandardTag.ORIGINAL_DATE).orElseThrow());
        TagEditor.write(file, MediaTags.builder().set(StandardTag.ORIGINAL_DATE, "1977-06-01").build(), options);
        var bytes = Files.readAllBytes(file);
        assertTrue(indexOf(bytes, latin("TORY")) < 0 && indexOf(bytes, latin("ORIGINALDATE")) > 0);
        assertEquals("1977-06-01", TagEditor.read(file).get(StandardTag.ORIGINAL_DATE).orElseThrow());
    }

    @Test
    @DisplayName("writes synchronized lyrics that are not LRC text as user text")
    void plainSyncedLyrics(@TempDir Path directory) throws Exception {
        var file = directory.resolve("plain.mp3");
        Files.write(file, plainMp3());
        TagEditor.write(file, MediaTags.builder().set(StandardTag.SYNCED_LYRICS, "no times here").build());
        var bytes = Files.readAllBytes(file);
        assertTrue(indexOf(bytes, latin("SYLT")) < 0 && indexOf(bytes, latin("SYNCEDLYRICS")) > 0);
        assertEquals("no times here", TagEditor.read(file).get(StandardTag.SYNCED_LYRICS).orElseThrow());
    }

    @Test
    @DisplayName("carries synchronized lyrics from a Vorbis comment into an ID3v2 SYLT frame")
    void syncedAcrossFormats(@TempDir Path directory) throws Exception {
        var flac = TagFixtures.copy(TagFixtures.audio("flac", List.of("-c:a", "flac")), directory);
        TagEditor.write(flac, MediaTags.builder().set(StandardTag.SYNCED_LYRICS, LRC).build());
        assertTrue(new String(Files.readAllBytes(flac), StandardCharsets.UTF_8).contains("SYNCEDLYRICS=[00:01.000]"));
        var mp3 = directory.resolve("carried.mp3");
        Files.write(mp3, plainMp3());
        TagEditor.write(mp3, TagEditor.read(flac));
        assertTrue(indexOf(Files.readAllBytes(mp3), latin("SYLT")) > 0);
        assertEquals(LRC, TagEditor.read(mp3).get(StandardTag.SYNCED_LYRICS).orElseThrow());
    }

    @Test
    @DisplayName("reads and writes the iTunes Sound Check comment as the iTunNORM tag and as ReplayGain")
    void soundCheck(@TempDir Path directory) throws Exception {
        var file = directory.resolve("soundcheck.mp3");
        // the value iTunes writes for a track 6.5 dB too loud: 1000 * 10^0.65 = 4467 (0x1173), 2500 * 10^0.65 = 11167
        // (0x2B9F), and a peak of 0x7EFA / 32768
        var norm = " 00001173 00001173 00002B9F 00002B9F 00024CA8 00024CA8 00007EFA 00007EFA 00024CA8 00024CA8";
        Files.write(file, concat(id3(frame("COMM", latin("\u0000engiTunNORM\u0000" + norm))), plainMp3()));
        var read = TagEditor.read(file);
        assertEquals(norm, read.get(SoundCheck.KEY).orElseThrow());
        var gains = ReplayGain.fromTags(read);
        assertEquals(-6.5, gains.trackGainDb(), 0.001);
        assertEquals(0x7EFA / 32768.0, gains.trackPeak(), 1e-12);
        TagEditor.write(file, read.toBuilder().set(StandardTag.TITLE, "Checked").build());
        assertTrue(indexOf(Files.readAllBytes(file), latin("engiTunNORM\u0000" + norm)) > 0,
                "the Sound Check comment is written back as iTunes wrote it");

        var m4a = TagFixtures.copy(TagFixtures.audio("m4a", List.of("-c:a", "aac", "-b:a", "64k")), directory);
        var tags = new ReplayGain(-6.5, 0.5, Double.NaN, Double.NaN).toTags(TagEditor.read(m4a),
                ReplayGain.TagFormat.SOUND_CHECK);
        TagEditor.write(m4a, tags);
        var written = TagEditor.read(m4a).get(SoundCheck.KEY).orElseThrow();
        assertEquals(" 00001173 00001173 00002B9F 00002B9F 00000000 00000000 00004000 00004000 00000000 00000000",
                written);
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var json = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-j", "-n",
                "-QuickTime:all", m4a.toString())), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"VolumeNormalization\": \"" + written + "\""), json);
    }

    static byte[] u32(long value) {
        return ByteBuffer.allocate(4).putInt((int) value).array();
    }

    static byte[] frame22(String id, byte[] content) {
        var header = new byte[6];
        System.arraycopy(latin(id), 0, header, 0, 3);
        header[3] = (byte) (content.length >>> 16);
        header[4] = (byte) (content.length >>> 8);
        header[5] = (byte) content.length;
        return concat(header, content);
    }

    static String exiftool(Path file) throws IOException {
        var arguments = new ArrayList<>(List.of("-j", "-n", "-a", "-ID3:all", file.toString()));
        return new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), arguments), StandardCharsets.UTF_8);
    }
}

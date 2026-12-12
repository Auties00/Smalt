package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.mpeg.internal.TrailingTags;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.Id3v1Tag;
import com.github.auties00.smalt.internal.tags.Id3v2Tag;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;

import static com.github.auties00.smalt.metadata.ApeAndAppendedTagsTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the legacy tags of MP3 and FLAC files that {@link TagEditor} reads and rewrites besides ID3v2, APE and the
 * Vorbis comments: the enhanced ID3v1 {@code TAG+} block, Lyrics3 v1 and v2.00 blocks, and ID3v2 tags in FLAC
 * files. Fixtures are ffmpeg encodes without tags, to which the tests append hand-built blocks laid out from the
 * Lyrics3 v2.00 specification and the {@code TAG+} layout; exiftool (which reads the {@code ID3v1_Enh} and
 * {@code Lyrics3} groups) is the black-box reader of both, and ffprobe and the FLAC demuxer read the FLAC output.
 */
@DisplayName("TAG+, Lyrics3 and ID3v2 in FLAC")
class LegacyTrailingTagsTest {
    /** A title of 30 characters, the most an ID3v1 field holds, and its continuation in a {@code TAG+} block. */
    static final String TITLE_HEAD = "A Title Thirty Characters Long";

    static final String TITLE_TAIL = " and continued in TAG+";

    static byte[] latin1(String text, int length) {
        var field = new byte[length];
        var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(bytes, 0, field, 0, Math.min(length, bytes.length));
        return field;
    }

    /** A {@code TAG+} block: title, artist and album continuations, speed, free-text genre, start and end times. */
    static byte[] enhanced(String title, String artist, String album, int speed, String genre, String start,
                           String end) {
        return concat("TAG+".getBytes(StandardCharsets.US_ASCII), latin1(title, 60), latin1(artist, 60),
                latin1(album, 60), new byte[]{(byte) speed}, latin1(genre, 30), latin1(start, 6), latin1(end, 6));
    }

    /** An ID3v1.1 tag. */
    static byte[] v1(String title, String artist, String album, int genre) {
        return concat("TAG".getBytes(StandardCharsets.US_ASCII), latin1(title, 30), latin1(artist, 30),
                latin1(album, 30), latin1("1999", 4), latin1("v1 comment", 28), new byte[]{0, 4, (byte) genre});
    }

    static byte[] field(String id, String value) {
        var bytes = value.getBytes(StandardCharsets.ISO_8859_1);
        return concat((id + String.format("%05d", bytes.length)).getBytes(StandardCharsets.US_ASCII), bytes);
    }

    /** A Lyrics3 v2.00 block of the given fields. */
    static byte[] lyrics200(byte[]... fields) {
        var body = concat("LYRICSBEGIN".getBytes(StandardCharsets.US_ASCII), concat(fields));
        return concat(body, (String.format("%06d", body.length) + "LYRICS200").getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] sampleLyrics() {
        return lyrics200(field("IND", "111"), field("LYR", "[00:01]First line\r\n[00:03]Second line"),
                field("INF", "Recorded live"), field("AUT", "Lyric Writer"),
                field("EAL", "An Extended Album Name Longer Than Thirty"), field("EAR", "Extended Artist Name"),
                field("ETT", "An Extended Title Longer Than Thirty Characters"), field("IMG", "cover.jpg||Cover||"));
    }

    /** Runs exiftool on a file and returns its tags as {@code Group:Name}. */
    static Map<String, String> exiftool(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var json = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-j", "-G1", "-s",
                "-charset", "Latin", "-ID3v1:all", "-ID3v1_Enh:all", "-Lyrics3:all", file.toString())),
                StandardCharsets.UTF_8);
        var result = new LinkedHashMap<String, String>();
        var matcher = Pattern.compile("\"([A-Za-z0-9_]+:[A-Za-z0-9]+)\": (\"((?:[^\"\\\\]|\\\\.)*)\"|[-0-9.]+)")
                .matcher(json);
        while (matcher.find()) {
            var value = matcher.group(3) != null ? matcher.group(3).replace("\\r", "\r").replace("\\n", "\n")
                    .replace("\\\"", "\"").replace("\\\\", "\\") : matcher.group(2);
            result.putIfAbsent(matcher.group(1), value);
        }
        return result;
    }

    static TrailingTags.Region last(byte[] file, TrailingTags.Kind kind) throws IOException, InterruptedException {
        var regions = trailing(file, Math.max(0, Id3v2Tag.size(file, 0)));
        return regions.stream().filter(region -> region.kind() == kind).reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("no " + kind + " in " + regions));
    }

    static final TagWriteOptions WITH_V1 = TagWriteOptions.builder().id3v1Mode(TagWriteOptions.Id3v1Mode.ALWAYS).build();

    @Nested
    @DisplayName("the enhanced TAG+ block")
    class Enhanced {
        @Test
        @DisplayName("continues the title, artist and album and replaces the genre, as exiftool reads them")
        void reads(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var file = write(directory, "plus.mp3", concat(bareMp3(), enhanced(TITLE_TAIL, "", " Album Tail", 2,
                    "Chiptune Folk", "001:02", "003:04"), v1(TITLE_HEAD, "Short Artist", "An Album Thirty Characters Lng",
                    17)));
            var tags = TagEditor.read(file);
            assertEquals(TITLE_HEAD + TITLE_TAIL, tags.get(StandardTag.TITLE).orElseThrow());
            assertEquals("Short Artist", tags.get(StandardTag.ARTIST).orElseThrow());
            assertEquals("An Album Thirty Characters Lng Album Tail", tags.get(StandardTag.ALBUM).orElseThrow());
            assertEquals("Chiptune Folk", tags.get(StandardTag.GENRE).orElseThrow());
            var exif = exiftool(file);
            assertEquals(tags.get(StandardTag.TITLE).orElseThrow(), exif.get("ID3v1:Title")
                    + exif.get("ID3v1_Enh:Title2"));
            assertEquals(tags.get(StandardTag.GENRE).orElseThrow(), exif.get("ID3v1_Enh:Genre"));
            assertEquals("Medium", exif.get("ID3v1_Enh:Speed"));
        }

        @Test
        @DisplayName("writes a TAG+ block for long fields and a genre without a code, which exiftool reads")
        void writes(@TempDir Path directory) throws IOException, MediaException, MediaException.Malformed,
                InterruptedException {
            var bare = bareMp3();
            var file = write(directory, "write.mp3", bare);
            var title = TITLE_HEAD + TITLE_TAIL;
            var artist = "An Artist Whose Name Takes Up More Than Thirty Bytes";
            var tags = MediaTags.builder().set(StandardTag.TITLE, title).set(StandardTag.ARTIST, artist)
                    .set(StandardTag.ALBUM, "Album").set(StandardTag.GENRE, "Vaporwave Ballads").build();
            TagEditor.write(file, tags, WITH_V1);
            var edited = Fixtures.read(file);
            assertArrayEquals(bare, audioOf(edited));
            var plus = region(edited, last(edited, TrailingTags.Kind.ID3V1_ENHANCED));
            var tag = region(edited, last(edited, TrailingTags.Kind.ID3V1));
            var entries = Id3v1Tag.parse(tag, 0, plus);
            assertTrue(entries.contains(new MediaTags.Entry("title", title)), entries.toString());
            assertTrue(entries.contains(new MediaTags.Entry("artist", artist)), entries.toString());
            assertTrue(entries.contains(new MediaTags.Entry("genre", "Vaporwave Ballads")), entries.toString());
            var exif = exiftool(file);
            assertEquals(title, exif.get("ID3v1:Title") + exif.get("ID3v1_Enh:Title2"));
            assertEquals(artist, exif.get("ID3v1:Artist") + exif.get("ID3v1_Enh:Artist2"));
            assertEquals("Vaporwave Ballads", exif.get("ID3v1_Enh:Genre"));
        }

        @Test
        @DisplayName("keeps the speed and times of an existing block and writes none when no field needs one")
        void keepsAndOmits(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var bare = bareMp3();
            var file = write(directory, "keep.mp3", concat(bare, enhanced("", "", "", 3, "", "000:10", "002:20"),
                    v1("Old", "Old Artist", "Old Album", 17)));
            var tags = MediaTags.builder().set(StandardTag.TITLE, "Short").set(StandardTag.GENRE, "Jazz").build();
            TagEditor.write(file, tags, TagWriteOptions.defaults());
            var exif = exiftool(file);
            assertEquals("Fast", exif.get("ID3v1_Enh:Speed"));
            assertEquals("000:10", exif.get("ID3v1_Enh:StartTime"));
            assertEquals("002:20", exif.get("ID3v1_Enh:EndTime"));
            assertEquals("Short", exif.get("ID3v1:Title"));
            assertEquals("Jazz", exif.get("ID3v1:Genre"));
            var plain = TagEditor.write(bare, tags, WITH_V1);
            var regions = trailing(plain, Id3v2Tag.size(plain, 0));
            assertEquals(List.of(TrailingTags.Kind.ID3V1), regions.stream().map(TrailingTags.Region::kind).toList());
        }
    }

    @Nested
    @DisplayName("Lyrics3 blocks")
    class Lyrics3 {
        @Test
        @DisplayName("reads the fields of a v2.00 block after APE and before ID3v1, as exiftool reads them")
        void readsV2(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var file = write(directory, "lyrics.mp3", concat(bareMp3(), sampleLyrics(), v1("Truncated Title", "", "",
                    255)));
            var tags = TagEditor.read(file);
            var exif = exiftool(file);
            assertEquals("An Extended Title Longer Than Thirty Characters", tags.get(StandardTag.TITLE).orElseThrow());
            assertEquals(exif.get("Lyrics3:ExtendedTrackTitle"), tags.get(StandardTag.TITLE).orElseThrow());
            assertEquals(exif.get("Lyrics3:ExtendedArtistName"), tags.get(StandardTag.ARTIST).orElseThrow());
            assertEquals(exif.get("Lyrics3:ExtendedAlbumName"), tags.get(StandardTag.ALBUM).orElseThrow());
            assertEquals(exif.get("Lyrics3:AdditionalInfo"), tags.get(StandardTag.COMMENT).orElseThrow());
            assertEquals(exif.get("Lyrics3:Author"), tags.get(StandardTag.LYRICIST).orElseThrow());
            assertEquals("[00:01]First line\n[00:03]Second line", tags.get(StandardTag.LYRICS).orElseThrow());
            assertEquals("1999", tags.get(StandardTag.DATE).orElseThrow(), "the ID3v1 tag adds what Lyrics3 lacks");
        }

        @Test
        @DisplayName("rewrites a v2.00 block with the new values, keeping its image links and the audio bytes")
        void rewritesV2(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var bare = bareMp3();
            var file = write(directory, "rewrite.mp3", concat(bare, sampleLyrics(), v1("Old", "", "", 255)));
            var tags = MediaTags.builder().set(StandardTag.TITLE, "New Title").set(StandardTag.ARTIST, "New Artist")
                    .set(StandardTag.LYRICS, "Line one\nLine two").set(StandardTag.LYRICIST, "New Writer").build();
            TagEditor.write(file, tags, TagWriteOptions.defaults());
            var edited = Fixtures.read(file);
            assertArrayEquals(bare, audioOf(edited));
            var exif = exiftool(file);
            assertEquals("New Title", exif.get("Lyrics3:ExtendedTrackTitle"));
            assertEquals("New Artist", exif.get("Lyrics3:ExtendedArtistName"));
            assertEquals("New Writer", exif.get("Lyrics3:Author"));
            assertEquals("Line one\r\nLine two", exif.get("Lyrics3:Lyrics"));
            assertEquals("101", exif.get("Lyrics3:Indications"), "lyrics without timestamps, the selection flag kept");
            assertNull(exif.get("Lyrics3:AdditionalInfo"), "the comment was removed");
            assertNull(exif.get("Lyrics3:ExtendedAlbumName"), "the album was removed");
            var block = new String(region(edited, last(edited, TrailingTags.Kind.LYRICS3)), StandardCharsets.ISO_8859_1);
            assertTrue(block.contains("IMG00018cover.jpg||Cover||"), block);
            assertEquals(tags.entries(), TagEditor.read(file).entries());
            var dropped = TagEditor.write(Fixtures.read(file), MediaTags.builder().set(StandardTag.DATE, "2000").build(),
                    TagWriteOptions.builder().preserveUnknown(false).build());
            assertTrue(trailing(dropped, Id3v2Tag.size(dropped, 0)).stream()
                    .noneMatch(region -> region.kind() == TrailingTags.Kind.LYRICS3), "a block left empty is dropped");
        }

        @Test
        @DisplayName("reads and rewrites a v1 block, which exiftool reads back")
        void v1Block(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var bare = bareMp3();
            var file = write(directory, "v1.mp3", concat(bare, "LYRICSBEGIN[00:01]la la la LYRICSEND"
                    .getBytes(StandardCharsets.US_ASCII), v1("V1", "", "", 255)));
            assertEquals("[00:01]la la la", TagEditor.read(file).get(StandardTag.LYRICS).orElseThrow());
            TagEditor.write(file, MediaTags.builder().set(StandardTag.TITLE, "T").set(StandardTag.LYRICS, "new words")
                    .build(), TagWriteOptions.defaults());
            var edited = Fixtures.read(file);
            var block = new String(region(edited, last(edited, TrailingTags.Kind.LYRICS3)), StandardCharsets.ISO_8859_1);
            assertEquals("LYRICSBEGINnew wordsLYRICSEND", block);
            assertEquals("new words", exiftool(file).get("Lyrics3:Lyrics"));
            assertArrayEquals(bare, audioOf(edited));
        }

        @Test
        @DisplayName("malformed v2.00 fields end the parse and raise nothing")
        void malformed() throws IOException, MediaException, InterruptedException {
            var bare = bareMp3();
            var block = lyrics200(field("ETT", "Good Title"), "LYR9999x".getBytes(StandardCharsets.US_ASCII));
            var tags = TagEditor.read(MediaSource.of(concat(bare, block, v1("V1", "", "", 255))));
            assertEquals("Good Title", tags.get(StandardTag.TITLE).orElseThrow());
            var random = new Random(0x1A3);
            var base = concat(bare, sampleLyrics(), enhanced("x", "y", "z", 1, "g", "000:00", "000:01"),
                    v1("V1", "", "", 255));
            var tail = sampleLyrics().length + 227 + 128;
            for (var round = 0; round < 300; round++) {
                var mutated = base.clone();
                for (var flips = 0; flips < 4; flips++) {
                    mutated[mutated.length - 1 - random.nextInt(tail)] = (byte) random.nextInt(256);
                }
                try {
                    var read = TagEditor.read(MediaSource.of(mutated));
                    TagEditor.write(mutated, read, TagWriteOptions.defaults());
                } catch (MediaException expected) {
                    // corrupt input may be rejected, but only with a MediaException
                }
            }
        }
    }

    @Nested
    @DisplayName("ID3v2 tags in FLAC")
    class Id3InFlac {
        @Test
        @DisplayName("reads a leading ID3v2 tag for the keys and picture the Vorbis comments lack, as the demuxer does")
        void readsLeading() throws IOException, MediaException, InterruptedException {
            var bare = bareFlac();
            var file = concat(id3v24(false, false, textFrame("TIT2", "Id3 Title"), textFrame("TPE1", "Id3 Artist"),
                    textFrame("TALB", "Id3 Album")), bare);
            var tags = TagEditor.read(MediaSource.of(file));
            assertEquals("Id3 Title", tags.get(StandardTag.TITLE).orElseThrow());
            assertEquals("Id3 Artist", tags.get(StandardTag.ARTIST).orElseThrow());
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                assertEquals("Id3 Title", demuxer.metadata().get("TIT2"));
            }
            var withComments = TagEditor.write(bare, MediaTags.builder().set(StandardTag.TITLE, "Vorbis Title").build(),
                    TagWriteOptions.defaults());
            var both = TagEditor.read(MediaSource.of(concat(id3v24(false, false, textFrame("TIT2", "Id3 Title"),
                    textFrame("TPE1", "Id3 Artist")), withComments)));
            assertEquals("Vorbis Title", both.get(StandardTag.TITLE).orElseThrow(), "the Vorbis comment wins");
            assertEquals("Id3 Artist", both.get(StandardTag.ARTIST).orElseThrow());
        }

        @Test
        @DisplayName("moves leading and appended ID3v2 tags into the Vorbis comments, which ffprobe reads")
        void migrates(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var bare = bareFlac();
            var file = write(directory, "id3.flac", concat(id3v24(false, false, textFrame("TIT2", "Id3 Title")), bare,
                    id3v24(true, false, textFrame("TCOM", "Appended Composer"))));
            var read = TagEditor.read(file);
            assertEquals("Appended Composer", read.get(StandardTag.COMPOSER).orElseThrow());
            TagEditor.write(file, read.toBuilder().set(StandardTag.ALBUM, "Added Album").build());
            var edited = Fixtures.read(file);
            assertEquals('f', edited[0], "the leading ID3v2 tag is dropped");
            assertTrue(trailing(edited, 0).isEmpty(), "the appended ID3v2 tag is dropped");
            assertArrayEquals(Arrays.copyOfRange(bare, flacFrames(bare), bare.length),
                    Arrays.copyOfRange(edited, flacFrames(edited), edited.length));
            var probe = TagFixtures.ffprobeTags(file);
            assertEquals("Id3 Title", probe.get("title"));
            assertEquals("Appended Composer", probe.get("composer"));
            assertEquals("Added Album", probe.get("album"));
        }

        @Test
        @DisplayName("reads Lyrics3 and TAG+ after the frames of a FLAC file")
        void trailingBlocks() throws IOException, MediaException, InterruptedException {
            var file = concat(bareFlac(), sampleLyrics(), enhanced(TITLE_TAIL, "", "", 0, "", "", ""),
                    v1(TITLE_HEAD, "", "", 255));
            var tags = TagEditor.read(MediaSource.of(file));
            assertEquals("An Extended Title Longer Than Thirty Characters", tags.get(StandardTag.TITLE).orElseThrow());
            assertEquals("Lyric Writer", tags.get(StandardTag.LYRICIST).orElseThrow());
            var edited = TagEditor.write(file, tags.toBuilder().set(StandardTag.LYRICS, "words").build(),
                    TagWriteOptions.defaults());
            var reread = TagEditor.read(MediaSource.of(edited));
            assertEquals("words", reread.get(StandardTag.LYRICS).orElseThrow());
            assertEquals(List.of(TrailingTags.Kind.LYRICS3, TrailingTags.Kind.ID3V1_ENHANCED, TrailingTags.Kind.ID3V1),
                    trailing(edited, 0).stream().map(TrailingTags.Region::kind).toList());
        }
    }
}

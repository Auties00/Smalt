package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ChapterEdition;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.internal.tags.Ebml;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MatroskaTag;
import com.github.auties00.smalt.metadata.MatroskaTag.SimpleTag;
import com.github.auties00.smalt.metadata.MatroskaTag.Targets;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static com.github.auties00.smalt.container.matroska.EbmlWriter.file;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.master;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.string;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the Matroska tags {@link MediaTags} does not fold into entries or track tags (RFC 9559 section 5.1.8): tags
 * of other target levels and of editions, chapters and attachments, {@code TagLanguage}, {@code TagLanguageBCP47},
 * {@code TagDefault} and {@code TagBinary}, read from files mkvmerge wrote from a tags XML file and written by the
 * tag editor and the muxer, as mkvextract reads them back.
 */
@DisplayName("Matroska tag targets, languages and binary values")
class MatroskaTagTargetsTest {
    private static final String TAGS_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Tags>
              <Tag><Targets><TargetTypeValue>70</TargetTypeValue><TargetType>COLLECTION</TargetType></Targets>
                <Simple><Name>TITLE</Name><String>Box set</String></Simple></Tag>
              <Tag><Targets><TargetTypeValue>50</TargetTypeValue></Targets>
                <Simple><Name>TITLE</Name><String>Movie</String></Simple>
                <Simple><Name>TITLE</Name><String>Film</String><TagLanguage>fre</TagLanguage>
                  <DefaultLanguage>0</DefaultLanguage></Simple>
                <Simple><Name>BLOB</Name><Binary format="hex">0102</Binary></Simple></Tag>
              <Tag><Targets><TargetTypeValue>30</TargetTypeValue></Targets>
                <Simple><Name>PART_NUMBER</Name><String>3</String></Simple></Tag>
            </Tags>
            """;

    private static byte[] audio() throws IOException {
        return Fixtures.read(Fixtures.tone("mka", 440, 48000, 1, 2, List.of("-c:a", "flac")));
    }

    private static String run(String tool, String... arguments) throws IOException {
        Oracle.assume(tool);
        return new String(Oracle.run(tool, Duration.ofMinutes(2), null, List.of(arguments)), StandardCharsets.UTF_8);
    }

    private static String extractTags(String name, byte[] file) throws IOException {
        var saved = MuxSupport.save(name + ".mka", file);
        var xml = saved.resolveSibling(name + ".xml");
        run("mkvextract", saved.toString(), "tags", xml.toString());
        return Files.readString(xml, StandardCharsets.UTF_8);
    }

    private static List<MatroskaTag> written() {
        return List.of(
                new MatroskaTag(new Targets(70, Optional.of("COLLECTION"), List.of(), List.of(), List.of(), List.of()),
                        List.of(SimpleTag.text("TITLE", "Saga"))),
                new MatroskaTag(new Targets(30, Optional.of("CHAPTER"), List.of(), List.of(), List.of(2L), List.of()),
                        List.of(SimpleTag.text("TITLE", "Second chapter"),
                                SimpleTag.text("TITLE", "Deuxième chapitre").withLanguage("fr-CA")
                                        .withDefaultLanguage(false))),
                new MatroskaTag(new Targets(50, Optional.empty(), List.of(), List.of(1L), List.of(), List.of()),
                        List.of(SimpleTag.text("COMMENT", "edition note").withLanguage("ger")
                                .withChildren(List.of(SimpleTag.binary("THUMB", new byte[]{9, 8, 7}))))));
    }

    private static List<ChapterEdition> editions() {
        return List.of(ChapterEdition.of(List.of(Chapter.of(0, 1_000_000, "One"),
                Chapter.of(1_000_000, 2_000_000, "Two"))));
    }

    @Test
    @DisplayName("reads the levels, languages, default flags and binary values of the tags mkvmerge wrote")
    void mkvmerge() throws IOException, MediaException, InterruptedException {
        Oracle.assume("mkvmerge");
        var directory = Files.createTempDirectory("mkvmerge-tags");
        var input = Files.write(directory.resolve("input.mka"), audio());
        var xml = Files.writeString(directory.resolve("tags.xml"), TAGS_XML);
        var output = directory.resolve("output.mka");
        run("mkvmerge", "-q", "-o", output.toString(), "--global-tags", xml.toString(), input.toString());
        var tags = TagEditor.read(output);
        assertEquals(List.of("Movie"), tags.getAll(StandardTag.TITLE));
        assertTrue(tags.matroskaTags().size() >= 3, tags.matroskaTags().toString());
        var collection = tags.matroskaTags().get(0);
        assertEquals(new Targets(70, Optional.of("COLLECTION"), List.of(), List.of(), List.of(), List.of()),
                collection.targets());
        assertEquals(List.of(SimpleTag.text("TITLE", "Box set")), collection.simpleTags());
        var album = tags.matroskaTags().get(1);
        assertEquals(Targets.of(50), album.targets());
        assertEquals(2, album.simpleTags().size());
        var film = album.simpleTags().getFirst();
        assertEquals(Optional.of("Film"), film.string());
        assertTrue(List.of("fr", "fre").contains(film.language()), film.language());
        assertEquals(false, film.defaultLanguage());
        assertEquals(SimpleTag.binary("BLOB", new byte[]{1, 2}), album.simpleTags().get(1));
        assertEquals(new MatroskaTag(Targets.of(30), List.of(SimpleTag.text("PART_NUMBER", "3"))),
                tags.matroskaTags().get(2));
        // a rewrite of the entries keeps every Matroska tag, as mkvextract reads them
        var rewritten = TagEditor.write(Files.readAllBytes(output), tags.toBuilder()
                .set(StandardTag.TITLE, "Retitled").build(), TagWriteOptions.defaults());
        MatroskaStructure.check(rewritten);
        assertEquals(tags.matroskaTags(), TagEditor.read(MediaSource.of(rewritten)).matroskaTags());
        var extracted = extractTags("tags-mkvmerge-rewritten", rewritten);
        assertTrue(extracted.contains("<TargetTypeValue>70</TargetTypeValue>"), extracted);
        assertTrue(extracted.contains("<String>Box set</String>"), extracted);
        assertTrue(extracted.contains("<DefaultLanguage>0</DefaultLanguage>"), extracted);
        assertTrue(extracted.contains("<Binary format=\"hex\">0102</Binary>"), extracted);
        // the title goes to the segment's Info element, which mkvmerge wrote
        assertEquals("Retitled", TagEditor.read(MediaSource.of(rewritten)).get(StandardTag.TITLE).orElseThrow());
    }

    @Test
    @DisplayName("the editor writes tags of a collection, a chapter and an edition, which mkvextract reads")
    void editor() throws Exception {
        var sink = MediaSink.memory();
        var source = MuxSupport.demux(audio());
        try (var muxer = new MatroskaMuxer(sink)) {
            Throwing.forEach(source.tracks(), muxer::addTrack);
            muxer.setTags(MediaTags.builder().set(StandardTag.TITLE, "Base").editions(editions()).build());
            Throwing.forEach(source.order(), muxer::writePacket);
            muxer.finish();
        }
        var base = MuxSupport.validated("tag-targets-base", sink.toByteArray());
        var edited = TagEditor.read(MediaSource.of(base)).toBuilder().matroskaTags(written()).build();
        var rewritten = TagEditor.write(base, edited, TagWriteOptions.defaults());
        MuxSupport.validated("tag-targets-edited", rewritten);
        var read = TagEditor.read(MediaSource.of(rewritten));
        assertEquals(written(), read.matroskaTags());
        assertEquals("Base", read.get(StandardTag.TITLE).orElseThrow());
        var extracted = extractTags("tags-edited", rewritten);
        assertTrue(extracted.contains("<TargetType>COLLECTION</TargetType>"), extracted);
        assertTrue(extracted.contains("<ChapterUID>2</ChapterUID>"), extracted);
        assertTrue(extracted.contains("<EditionUID>1</EditionUID>"), extracted);
        assertTrue(extracted.contains("<String>Deuxième chapitre</String>"), extracted);
        assertTrue(extracted.contains("<TagLanguageIETF>fr-CA</TagLanguageIETF>"), extracted);
        assertTrue(extracted.contains("<DefaultLanguage>0</DefaultLanguage>"), extracted);
        assertTrue(extracted.contains("<TagLanguage>ger</TagLanguage>"), extracted);
        assertTrue(extracted.contains("<Binary format=\"hex\">090807</Binary>"), extracted);
        // removing them rewrites the Tags element without them
        var removed = TagEditor.write(rewritten, read.toBuilder().matroskaTags(List.of()).build(),
                TagWriteOptions.defaults());
        assertEquals(List.of(), TagEditor.read(MediaSource.of(removed)).matroskaTags());
        assertEquals("Base", TagEditor.read(MediaSource.of(removed)).get(StandardTag.TITLE).orElseThrow());
    }

    @Test
    @DisplayName("the muxer writes the Matroska tags, which the editor reads back")
    void muxer() throws Exception {
        var sink = MediaSink.memory();
        var source = MuxSupport.demux(audio());
        try (var muxer = new MatroskaMuxer(sink)) {
            Throwing.forEach(source.tracks(), muxer::addTrack);
            muxer.setTags(MediaTags.builder().set(StandardTag.TITLE, "Muxed").editions(editions())
                    .matroskaTags(written()).build());
            Throwing.forEach(source.order(), muxer::writePacket);
            muxer.finish();
        }
        var output = MuxSupport.validated("tag-targets-muxed", sink.toByteArray());
        assertEquals(written(), TagEditor.read(MediaSource.of(output)).matroskaTags());
    }

    @Test
    @DisplayName("a TagLanguageBCP47 takes precedence over TagLanguage, and a level out of range reads as 50")
    void languages() throws IOException, MediaException, InterruptedException {
        var data = file("matroska", false, master(EbmlIds.INFO, uint(EbmlIds.TIMESTAMP_SCALE, 1_000_000)),
                MatroskaDemuxerTest.pcmTrack(1, 0),
                master(EbmlIds.TAGS,
                        master(EbmlIds.TAG, master(EbmlIds.TARGETS, uint(EbmlIds.TARGET_TYPE_VALUE, 99),
                                        uint(EbmlIds.TAG_EDITION_UID, 0)),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "TITLE"),
                                        string(EbmlIds.TAG_LANGUAGE, "por"),
                                        string(EbmlIds.TAG_LANGUAGE_BCP47, "pt-BR"),
                                        string(EbmlIds.TAG_STRING, "Título"))),
                        master(EbmlIds.TAG, master(EbmlIds.TARGETS, uint(EbmlIds.TARGET_TYPE_VALUE, 60)),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_STRING, "nameless")))));
        var tags = TagEditor.read(MediaSource.of(data));
        // the first tag, of a level out of range and an edition identifier of 0 (every edition), is a Matroska tag of
        // the default level; the second has no named simple tag and stays opaque
        assertEquals(List.of(), tags.getAll(StandardTag.TITLE));
        assertEquals(List.of(new MatroskaTag(Targets.of(50), List.of(SimpleTag.text("TITLE", "Título")
                .withLanguage("pt-BR")))), tags.matroskaTags());
    }

    @Test
    @DisplayName("an edit keeps the languages of the text tags it does not change")
    void editKeepsLanguages() throws IOException, MediaException, InterruptedException {
        var data = file("matroska", false, master(EbmlIds.INFO, uint(EbmlIds.TIMESTAMP_SCALE, 1_000_000)),
                MatroskaDemuxerTest.pcmTrack(1, 0),
                master(EbmlIds.TAGS,
                        master(EbmlIds.TAG, master(EbmlIds.TARGETS),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "ALBUM"),
                                        string(EbmlIds.TAG_LANGUAGE, "fre"), string(EbmlIds.TAG_STRING, "Album")),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "ARTIST"),
                                        string(EbmlIds.TAG_LANGUAGE, "por"),
                                        string(EbmlIds.TAG_LANGUAGE_BCP47, "pt-BR"),
                                        string(EbmlIds.TAG_STRING, "Artista"),
                                        master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "SORT_WITH"),
                                                string(EbmlIds.TAG_LANGUAGE, "ita"),
                                                string(EbmlIds.TAG_STRING, "Artista, La"))),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "PART_NUMBER"),
                                        string(EbmlIds.TAG_LANGUAGE, "spa"), string(EbmlIds.TAG_STRING, "3")),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "TOTAL_PARTS"),
                                        string(EbmlIds.TAG_LANGUAGE, "cat"), string(EbmlIds.TAG_STRING, "9"))),
                        master(EbmlIds.TAG, master(EbmlIds.TARGETS, uint(EbmlIds.TARGET_TYPE_VALUE, 30)),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "REPLAYGAIN_GAIN"),
                                        string(EbmlIds.TAG_LANGUAGE, "ger"), string(EbmlIds.TAG_STRING, "-3.00 dB"))),
                        master(EbmlIds.TAG, master(EbmlIds.TARGETS, uint(EbmlIds.TAG_TRACK_UID, 1)),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "COMMENT"),
                                        string(EbmlIds.TAG_LANGUAGE, "jpn"), string(EbmlIds.TAG_STRING, "Kommento")),
                                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "COMPOSER"),
                                        string(EbmlIds.TAG_LANGUAGE, "dut"), string(EbmlIds.TAG_STRING, "Old")))));
        var tags = TagEditor.read(MediaSource.of(data));
        var track = tags.tracks().getFirst();
        var edited = tags.toBuilder().set(StandardTag.GENRE, "Jazz").set(StandardTag.ALBUM, "Album")
                .track(track.withTags(track.tags().toBuilder().set(StandardTag.COMPOSER, "New").build()))
                .build();
        var output = TagEditor.write(data, edited, TagWriteOptions.defaults());
        var reread = TagEditor.read(MediaSource.of(output));
        assertEquals(List.of("Jazz"), reread.getAll(StandardTag.GENRE));
        assertEquals(List.of("Album"), reread.getAll(StandardTag.ALBUM));
        assertEquals(List.of("New"), reread.tracks().getFirst().tags().getAll(StandardTag.COMPOSER));
        var languages = simpleTagLanguages(output);
        assertTrue(languages.contains("ALBUM fre"), languages.toString());
        assertTrue(languages.contains("ARTIST por pt-BR"), languages.toString());
        assertTrue(languages.contains("SORT_WITH ita"), languages.toString());
        assertTrue(languages.contains("PART_NUMBER spa"), languages.toString());
        assertTrue(languages.contains("TOTAL_PARTS cat"), languages.toString());
        assertTrue(languages.contains("REPLAYGAIN_GAIN ger"), languages.toString());
        assertTrue(languages.contains("COMMENT jpn"), languages.toString());
        // a changed or new value has no language of its own
        assertTrue(languages.contains("COMPOSER und"), languages.toString());
        assertTrue(languages.contains("GENRE und"), languages.toString());
    }

    /** Lists every {@code SimpleTag} of a file as its name, {@code TagLanguage} and {@code TagLanguageBCP47}. */
    private static List<String> simpleTagLanguages(byte[] file) throws MediaException {
        var result = new java.util.ArrayList<String>();
        collectLanguages(file, Ebml.children(file, 0, file.length, MediaLimits.defaults()), result);
        return result;
    }

    private static void collectLanguages(byte[] data, List<Ebml.Element> elements, List<String> result)
            throws MediaException {
        for (var element : elements) {
            var children = Ebml.children(data, element.data(), element.end(), MediaLimits.defaults());
            if (element.id() == EbmlIds.SEGMENT || element.id() == EbmlIds.TAGS || element.id() == EbmlIds.TAG) {
                collectLanguages(data, children, result);
            } else if (element.id() == EbmlIds.SIMPLE_TAG) {
                var language = Ebml.find(children, EbmlIds.TAG_LANGUAGE);
                var bcp47 = Ebml.find(children, EbmlIds.TAG_LANGUAGE_BCP47);
                result.add(Ebml.string(data, Ebml.find(children, EbmlIds.TAG_NAME)) + " "
                        + (language != null ? Ebml.string(data, language) : "und")
                        + (bcp47 != null ? " " + Ebml.string(data, bcp47) : ""));
                collectLanguages(data, children, result);
            }
        }
    }

    @Test
    @DisplayName("validates targets and simple tags")
    void validation() {
        assertThrows(IllegalArgumentException.class, () -> Targets.of(0));
        assertThrows(IllegalArgumentException.class, () -> Targets.of(71));
        assertThrows(IllegalArgumentException.class, () -> new Targets(50, Optional.empty(), List.of(0L), List.of(),
                List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new MatroskaTag(Targets.of(50), List.of()));
        assertThrows(IllegalArgumentException.class, () -> SimpleTag.text("", "x"));
        assertThrows(IllegalArgumentException.class, () -> SimpleTag.text("A", "x").withLanguage(" "));
        var blob = new byte[]{1};
        var binary = SimpleTag.binary("B", blob);
        blob[0] = 2;
        assertEquals(1, binary.binary().orElseThrow()[0], "the value is copied");
        assertEquals(HexFormat.of().formatHex(new byte[]{1}), HexFormat.of().formatHex(binary.binary().orElseThrow()));
    }
}

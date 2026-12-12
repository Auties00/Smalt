package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ChapterEdition;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the URL, image and skip type of a chapter: ID3v2 {@code CHAP} frames with embedded {@code WXXX} and
 * {@code APIC} frames (ID3v2 Chapter Frame Addendum), the {@code href} box of QuickTime chapter text samples, and
 * Matroska's {@code ChapterSkipType} (RFC 9559), written by the tag editor and the muxers and read back by the
 * demuxers, ffprobe, mkvmerge, mkvinfo and mkvextract.
 */
@DisplayName("Chapter URLs, images and skip types")
class ChapterLinksTest {
    private static AttachedPicture image() throws IOException {
        return AttachedPicture.of(AttachedPicture.Type.OTHER, "image/png", "chapter art",
                Fixtures.read(TagFixtures.cover()));
    }

    /** Returns the chapters of a file with URLs and an image added. */
    private static List<Chapter> linked(List<Chapter> chapters) throws IOException {
        var result = new ArrayList<Chapter>();
        for (var index = 0; index < chapters.size(); index++) {
            var chapter = chapters.get(index).withUrl("https://example.com/chapter/" + (index + 1));
            result.add(index == 0 ? chapter.withImage(image()) : chapter);
        }
        return result;
    }

    private static String run(String tool, String... arguments) throws IOException {
        Oracle.assume(tool);
        return new String(Oracle.run(tool, Duration.ofMinutes(2), null, List.of(arguments)), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("ID3v2 CHAP frames store the URL and image in WXXX and APIC sub-frames")
    void id3(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        var file = TagFixtures.copy(TagFixtures.audio("mp3", List.of()), directory);
        var tags = TagEditor.read(file);
        assertEquals(2, tags.chapters().size());
        // ffprobe reads the chapters whose frames hold WXXX sub-frames (ffmpeg 8.0.3 leaves out a chapter whose
        // frame holds an APIC sub-frame, so it checks the URLs alone)
        var urls = tags.chapters().stream().map(chapter -> chapter.withUrl("https://example.com/")).toList();
        TagEditor.write(file, tags.toBuilder().chapters(urls).build());
        var probe = run("ffprobe", "-v", "error", "-show_chapters", "-of", "json", file.toString());
        assertTrue(probe.contains("\"title\": \"Intro\"") && probe.contains("\"title\": \"Middle\""), probe);
        assertEquals(urls, TagEditor.read(file).chapters());
        var chapters = linked(tags.chapters());
        TagEditor.write(file, tags.toBuilder().chapters(chapters).build());
        assertEquals(chapters, TagEditor.read(file).chapters());
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Fixtures.read(file)))) {
            assertEquals(chapters, demuxer.chapters());
        }
        // a later edit of the other tags keeps the chapter frames as they are
        TagEditor.write(file, TagEditor.read(file).toBuilder().set(StandardTag.TITLE, "Linked").build());
        assertEquals(chapters, TagEditor.read(file).chapters());
    }

    @Test
    @DisplayName("QuickTime chapter text samples store the URL in an href box")
    void quickTime(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        var file = TagFixtures.copy(TagFixtures.audio("m4a", List.of()), directory);
        var tags = TagEditor.read(file);
        assertEquals(2, tags.chapters().size());
        var chapters = new ArrayList<Chapter>();
        for (var chapter : linked(tags.chapters())) {
            chapters.add(chapter.withImage(null));
        }
        TagEditor.write(file, tags.toBuilder().chapters(chapters).build());
        assertEquals(chapters, TagEditor.read(file).chapters());
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Fixtures.read(file)))) {
            assertEquals(chapters, demuxer.chapters());
        }
        // TextHyperTextBox: its size, type, the start and end character offsets of the five-character title, then
        // the URL with an 8-bit length and an empty alternate URL
        var bytes = new String(Fixtures.read(file), StandardCharsets.ISO_8859_1);
        var url = "https://example.com/chapter/1";
        var box = "\0\0\0" + (char) (14 + url.length()) + "href\0\0\0\u0005" + (char) url.length() + url + "\0";
        assertTrue(bytes.contains(box), "the href box of the first chapter");
        assertTrue(run("ffprobe", "-v", "error", "-show_chapters", "-of", "json", file.toString())
                .contains("\"title\": \"Intro\""));
    }

    @Test
    @DisplayName("Matroska chapters store the skip type as ChapterSkipType, in a version 5 file")
    void matroskaSkipType() throws Exception {
        var chapters = List.of(Chapter.of(0, 500_000, "Opening").withSkipType(Chapter.SkipType.OPENING_CREDITS),
                Chapter.of(500_000, 1_500_000, "Story").withSkipType(Chapter.SkipType.NO_SKIPPING),
                Chapter.of(1_500_000, 2_000_000, "Credits").withSkipType(Chapter.SkipType.END_CREDITS));
        var source = MuxSupport.demux(Fixtures.read(Fixtures.tone("mka", 440, 48000, 1, 2, List.of("-c:a", "flac"))));
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            Throwing.forEach(source.tracks(), muxer::addTrack);
            muxer.setTags(MediaTags.builder().chapters(chapters).build());
            Throwing.forEach(source.order(), muxer::writePacket);
            muxer.finish();
        }
        var output = MuxSupport.validated("chapter-skip", sink.toByteArray());
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(output))) {
            assertEquals(chapters, demuxer.chapters());
        }
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(output), DemuxerOptions.builder()
                .virtualTimeline(false).build())) {
            assertEquals(chapters, demuxer.chapters());
        }
        assertEquals(chapters, TagEditor.read(MediaSource.of(output)).chapters());
        var saved = MuxSupport.save("chapter-skip.mka", output);
        var info = run("mkvinfo", saved.toString());
        assertTrue(info.contains("Document type version: 5"), info);
        var xml = saved.resolveSibling("chapter-skip.xml");
        run("mkvextract", saved.toString(), "chapters", xml.toString());
        var extracted = Files.readString(xml, StandardCharsets.UTF_8);
        assertTrue(extracted.contains("<ChapterSkipType>1</ChapterSkipType>")
                && extracted.contains("<ChapterSkipType>0</ChapterSkipType>")
                && extracted.contains("<ChapterSkipType>2</ChapterSkipType>"), extracted);
        // the tag editor writes a new skip type
        var edited = TagEditor.write(output, TagEditor.read(MediaSource.of(output)).toBuilder()
                .chapters(List.of(chapters.get(0).withSkipType(Chapter.SkipType.RECAP), chapters.get(1),
                        chapters.get(2))).build(), TagWriteOptions.defaults());
        assertEquals(Optional.of(Chapter.SkipType.RECAP),
                TagEditor.read(MediaSource.of(edited)).chapters().getFirst().skipType());
    }

    @Test
    @DisplayName("reads the ChapterSkipType of a chapters file mkvmerge muxed")
    void mkvmergeSkipType() throws IOException, MediaException, InterruptedException {
        Oracle.assume("mkvmerge");
        var directory = Files.createTempDirectory("mkvmerge-skip");
        var input = Files.write(directory.resolve("input.mka"),
                Fixtures.read(Fixtures.tone("mka", 440, 48000, 1, 2, List.of("-c:a", "flac"))));
        var xml = Files.writeString(directory.resolve("chapters.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <Chapters><EditionEntry>
                  <ChapterAtom><ChapterUID>1</ChapterUID><ChapterTimeStart>00:00:00.000</ChapterTimeStart>
                    <ChapterTimeEnd>00:00:01.000</ChapterTimeEnd><ChapterSkipType>3</ChapterSkipType>
                    <ChapterDisplay><ChapterString>Recap</ChapterString></ChapterDisplay></ChapterAtom>
                  <ChapterAtom><ChapterUID>2</ChapterUID><ChapterTimeStart>00:00:01.000</ChapterTimeStart>
                    <ChapterTimeEnd>00:00:02.000</ChapterTimeEnd><ChapterSkipType>6</ChapterSkipType>
                    <ChapterDisplay><ChapterString>Ad</ChapterString></ChapterDisplay></ChapterAtom>
                </EditionEntry></Chapters>
                """);
        var output = directory.resolve("output.mka");
        run("mkvmerge", "-q", "-o", output.toString(), "--chapters", xml.toString(), input.toString());
        var chapters = TagEditor.read(output).chapters();
        assertEquals(List.of(Optional.of(Chapter.SkipType.RECAP), Optional.of(Chapter.SkipType.ADVERTISEMENT)),
                chapters.stream().map(Chapter::skipType).toList());
    }

    @Test
    @DisplayName("the chapter copies keep or replace the URL, image and skip type")
    void api() throws IOException {
        var chapter = Chapter.of(0, 1000, "A").withUrl("https://example.com/").withImage(image())
                .withSkipType(Chapter.SkipType.PREVIEW);
        var moved = chapter.withSpan(500, 2000);
        assertEquals(List.of(500L, 2000L), List.of(moved.startMicros(), moved.endMicros()));
        assertEquals(chapter.url(), moved.url());
        assertEquals(chapter.image(), moved.image());
        assertEquals(chapter.skipType(), moved.withTitles(List.of(new Chapter.Title("A", "eng"))).skipType());
        assertEquals(Optional.empty(), chapter.withUrl(null).url());
        assertThrows(IllegalArgumentException.class, () -> chapter.withUrl(""));
        assertEquals(Optional.empty(), Chapter.SkipType.of(8));
        assertEquals(Optional.of(Chapter.SkipType.INTERMISSION), Chapter.SkipType.of(7));
        assertEquals(ChapterEdition.of(List.of(chapter)).chapters().getFirst(), chapter);
    }
}

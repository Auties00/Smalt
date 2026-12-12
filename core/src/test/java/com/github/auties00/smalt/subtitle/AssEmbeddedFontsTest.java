package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.subtitle.AssDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the fonts an ASS script embeds in its {@code [Fonts]} section. The script
 * ({@code smalt-ass-embedded-fonts.ass}) is written by {@code tools/testdata/fonts/make-ass-fonts.py}, an encoder
 * written from the SSA v4.00+ specification alone, around the synthetic test font and two truncations of it (so it
 * holds final groups of three, one and two bytes), with a fourth entry whose text the encoding cannot produce; the
 * decoded fonts must be those files byte for byte, and the damaged one is skipped as libass skips it.
 */
@DisplayName("ASS embedded fonts")
class AssEmbeddedFontsTest {
    @Test
    @DisplayName("decodes the fonts of the [Fonts] section into attachments")
    void attachments() throws IOException, MediaException, InterruptedException {
        byte[] font;
        try (var stream = AssEmbeddedFontsTest.class.getResourceAsStream("smalt-test.ttf")) {
            font = stream.readAllBytes();
        }
        assertEquals(0, font.length % 3);
        var data = Files.readAllBytes(Conformance.vector("smalt-ass-embedded-fonts.ass"));
        try (var demuxer = new AssDemuxer(MediaSource.of(data))) {
            var attachments = demuxer.attachments();
            assertEquals(List.of("smalt-test_0.ttf", "tail1_0.ttf", "tail2_0.ttf"),
                    attachments.stream().map(attachment -> attachment.fileName()).toList());
            for (var attachment : attachments) {
                assertEquals("font/ttf", attachment.mediaType());
            }
            assertArrayEquals(font, attachments.get(0).data());
            assertArrayEquals(Arrays.copyOf(font, font.length - 2), attachments.get(1).data());
            assertArrayEquals(Arrays.copyOf(font, font.length - 1), attachments.get(2).data());
            var decoded = SubtitleFont.of(attachments.getFirst().data());
            assertTrue(decoded.canDisplay('#'));
            assertEquals(9, decoded.glyphCount());
            // the section stays in the header, so a muxer writes the script back whole
            var header = new String(demuxer.tracks().getFirst().codecConfig().orElseThrow());
            assertTrue(header.contains("[Fonts]\nfontname: smalt-test_0.ttf\n"), header);
        }
        var cues = Subtitles.read(MediaSource.of(data));
        assertEquals(1, cues.size());
        assertEquals("#T#", cues.getFirst().text());
    }
}

package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Edits the tags of MP4 files whose boxes are shorter than the fields {@link TagEditor} reads from them: empty ones,
 * and ones a 16-byte header leaves less payload than their size suggests.
 */
@DisplayName("MP4 boxes shorter than their fields")
class Mp4BoxBoundsTest {
    /** A box with an 8-byte header, or with a 16-byte one when {@code wide}. */
    private static byte[] box(String type, boolean wide, byte[]... children) {
        var payload = new ByteArrayOutputStream();
        for (var child : children) {
            payload.writeBytes(child);
        }
        var header = wide ? 16 : 8;
        var out = ByteBuffer.allocate(header + payload.size());
        out.putInt(wide ? 1 : out.capacity()).put(type.getBytes(StandardCharsets.ISO_8859_1));
        if (wide) {
            out.putLong(out.capacity());
        }
        return out.put(payload.toByteArray()).array();
    }

    /** A file of a {@code moov} box with the given children, the last box of the file. */
    private static byte[] file(byte[]... children) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(box("ftyp", false, "isom".getBytes(StandardCharsets.US_ASCII), new byte[4],
                "isom".getBytes(StandardCharsets.US_ASCII)));
        out.writeBytes(box("moov", false, children));
        return out.toByteArray();
    }

    private static void assertEditable(byte[] file) throws MediaException, InterruptedException {
        TagEditor.read(file);
        var written = TagEditor.write(file, MediaTags.builder().set(StandardTag.TITLE, "Title").build(),
                TagWriteOptions.defaults());
        assertEquals("Title", TagEditor.read(written).get(StandardTag.TITLE).orElseThrow());
    }

    @Test
    @DisplayName("a movie header without a payload")
    void emptyMovieHeader() throws MediaException, InterruptedException {
        assertEditable(file(box("mvhd", false)));
    }

    @ParameterizedTest(name = "{0} of {1} payload bytes")
    @CsvSource({"mvhd, 0", "mvhd, 16", "mvhd, 23", "mvhd, 28"})
    @DisplayName("a movie header with a 16-byte header")
    void wideMovieHeader(String type, int size) throws MediaException, InterruptedException {
        var payload = new byte[size];
        if (size > 0) {
            payload[0] = 1;
        }
        assertEditable(file(box(type, true, payload)));
    }

    @ParameterizedTest(name = "{0} bytes")
    @CsvSource({"0", "3", "8", "15"})
    @DisplayName("a track header and a handler with 16-byte headers")
    void wideTrackBoxes(int size) throws MediaException, InterruptedException {
        assertEditable(file(box("trak", false, box("tkhd", true, new byte[size]))));
        assertEditable(file(box("trak", false, box("mdia", false, box("hdlr", true, new byte[Math.min(size, 11)])))));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"covr", "gnre", "trkn", "tmpo", "\u00a9nam"})
    @DisplayName("an item whose data atom is all header")
    void wideItemData(String item) throws MediaException, InterruptedException {
        var ilst = box("ilst", false, box(item, false, box("data", true)));
        assertEditable(file(box("udta", false, box("meta", false, new byte[4], ilst))));
    }

    @Test
    @DisplayName("a metadata handler and a QuickTime text atom with 16-byte headers")
    void wideUserData() throws MediaException, InterruptedException {
        assertEditable(file(box("udta", false, box("meta", false, new byte[4], box("hdlr", true, new byte[4])))));
        assertEditable(file(box("udta", false, box("\u00a9nam", true))));
    }
}

package com.github.auties00.smalt.internal.limits;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.exception.MediaException.LimitExceeded.Limit;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.xml.XmlReader;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagReadOptions;
import com.github.auties00.smalt.metadata.XmpPacket;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleDecoder;
import com.github.auties00.smalt.subtitle.SubtitleFont;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleRenderer;
import com.github.auties00.smalt.subtitle.SubtitleStyle;
import com.github.auties00.smalt.testkit.HeifBuilder;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Structures no specification bounds: their entries and nesting are checked against the caller's limits, which the
 * failure reports and which the caller can raise.
 */
@DisplayName("Entry and depth limits")
class StructureLimitsTest {
    private static MediaLimits depth(int maxDepth) {
        return MediaLimits.builder().maxDepth(maxDepth).build();
    }

    private static MediaLimits entries(int maxEntries) {
        return MediaLimits.builder().maxEntries(maxEntries).build();
    }

    private static MediaException.LimitExceeded exceeds(Limit limit, long allowed, Executable executable) {
        var exceeded = assertThrows(MediaException.LimitExceeded.class, executable);
        assertEquals(limit, exceeded.limit(), exceeded.getMessage());
        assertEquals(allowed, exceeded.allowed(), exceeded.getMessage());
        assertTrue(exceeded.requested() > allowed, exceeded.getMessage());
        return exceeded;
    }

    @Nested
    @DisplayName("XML")
    class Xml {
        private static String nested(int levels) {
            return "<a>".repeat(levels) + "</a>".repeat(levels);
        }

        @Test
        @DisplayName("bounds the nesting of elements at exactly the limit")
        void depthLimit() throws MediaException.Malformed, MediaException.LimitExceeded {
            XmlReader.parse(nested(64), MediaLimits.DEFAULT);
            exceeds(Limit.DEPTH, 64, () -> XmlReader.parse(nested(65), MediaLimits.DEFAULT));
            XmlReader.parse(nested(100), depth(100));
        }

        @Test
        @DisplayName("bounds the number of elements at exactly the limit")
        void entryLimit() throws MediaException.Malformed, MediaException.LimitExceeded {
            var document = "<r>" + "<a/>".repeat(9) + "</r>";
            XmlReader.parse(document, entries(10));
            exceeds(Limit.ENTRIES, 9, () -> XmlReader.parse(document, entries(9)));
        }

        private static String xmp(int structures) {
            var open = "<n:s xmlns:n=\"urn:n\" rdf:parseType=\"Resource\">".repeat(structures);
            return "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description>" + open
                    + "<n:leaf xmlns:n=\"urn:n\">deep</n:leaf>" + "</n:s>".repeat(structures)
                    + "</rdf:Description></rdf:RDF>";
        }

        @Test
        @DisplayName("XMP keeps every structure the limits admit, and writes it back")
        void xmpStructures() throws MediaException {
            var packet = XmpPacket.parse(xmp(40));
            assertTrue(packet.toXml().contains("deep"), "the innermost value is kept");
            assertEquals(packet.properties(), XmpPacket.parse(packet.toBytes()).properties());
            exceeds(Limit.DEPTH, 64, () -> XmpPacket.parse(xmp(80)));
            assertTrue(XmpPacket.parse(xmp(80).getBytes(StandardCharsets.UTF_8), depth(128)).toXml().contains("deep"));
        }

        @Test
        @DisplayName("TTML packets are decoded under the limits of the decoder")
        void ttml() throws MediaException {
            var document = "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>"
                    + "<p begin=\"0s\" end=\"1s\">a</p><p begin=\"1s\" end=\"2s\">b</p></div></body></tt>";
            var track = DataTrack.builder().id(1).codec(Codec.TTML).timeBase(new Rational(1, 1000)).build();
            var packet = new Packet(1, document.getBytes(StandardCharsets.UTF_8), 0, 0, 2000, Set.of(PacketFlag.KEY),
                    PacketSideData.NONE);
            assertEquals(2, new SubtitleDecoder(track).decodeAll(packet).size());
            exceeds(Limit.ENTRIES, 4, () -> new SubtitleDecoder(track, null, entries(4)).decodeAll(packet));
            exceeds(Limit.DEPTH, 3, () -> new SubtitleDecoder(track, null, depth(3)).decodeAll(packet));
        }
    }

    @Nested
    @DisplayName("tag files")
    class TagFiles {
        private static byte[] wave(int chunks) {
            var buffer = ByteBuffer.allocate(12 + 24 + 8 * chunks + 8).order(ByteOrder.LITTLE_ENDIAN);
            buffer.put("RIFF".getBytes(StandardCharsets.ISO_8859_1)).putInt(buffer.capacity() - 8)
                    .put("WAVE".getBytes(StandardCharsets.ISO_8859_1));
            buffer.put("fmt ".getBytes(StandardCharsets.ISO_8859_1)).putInt(16).putShort((short) 1).putShort((short) 1)
                    .putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
            for (var chunk = 0; chunk < chunks; chunk++) {
                buffer.put("none".getBytes(StandardCharsets.ISO_8859_1)).putInt(0);
            }
            return buffer.put("data".getBytes(StandardCharsets.ISO_8859_1)).putInt(0).array();
        }

        @Test
        @DisplayName("bound the chunks of a RIFF file by the read options")
        void riff() throws IOException, MediaException, InterruptedException {
            var file = wave(98);
            TagEditor.read(MediaSource.of(file), TagReadOptions.builder().limits(entries(100)).build());
            exceeds(Limit.ENTRIES, 99, () -> TagEditor.read(MediaSource.of(file),
                    TagReadOptions.builder().limits(entries(99)).build()));
        }
    }

    @Nested
    @DisplayName("HEIF items")
    class Items {
        /** Items each constructed from the next through a number of one-byte extents, alternating between two. */
        private static byte[] chain(int levels, int extents, int[] first) {
            var builder = new HeifBuilder();
            var items = new int[levels][2];
            for (var level = 0; level < levels; level++) {
                for (var twin = 0; twin < 2; twin++) {
                    items[level][twin] = builder.item("av01", new byte[]{1});
                }
            }
            for (var level = 0; level < levels - 1; level++) {
                for (var twin = 0; twin < 2; twin++) {
                    var list = new HeifBuilder.Extent[extents];
                    for (var extent = 0; extent < extents; extent++) {
                        list[extent] = new HeifBuilder.Extent(0, 1, 1 + extent % 2);
                    }
                    builder.extents(items[level][twin], 2, list);
                    builder.reference("iloc", items[level][twin], items[level + 1]);
                }
            }
            first[0] = items[0][0];
            return builder.primary(first[0]).build();
        }

        @Test
        @DisplayName("constructed from others bound the nesting")
        void construction() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
            var first = new int[1];
            var data = chain(20, 1, first);
            var file = HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
            var item = file.item(first[0]);
            assertEquals(1, file.readItem(MediaSource.of(data), item, MediaLimits.DEFAULT).length);
            assertEquals(1, file.readItem(MediaSource.of(data), item, depth(20)).length);
            exceeds(Limit.DEPTH, 19, () -> file.readItem(MediaSource.of(data), item, depth(19)));
        }

        @Test
        @DisplayName("constructed from others many times over bound the extents read in all")
        void fanOut() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                MediaException.LimitExceeded, InterruptedException {
            var first = new int[1];
            var data = chain(32, 8, first);
            var file = HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> exceeds(Limit.ENTRIES, 1 << 20,
                    () -> file.readItem(MediaSource.of(data), file.item(first[0]), MediaLimits.DEFAULT)));
        }
    }

    @Nested
    @DisplayName("subtitle drawing")
    class Drawing {
        private static byte[] font() {
            try (var stream = SubtitleRenderer.class.getResourceAsStream("smalt-test.ttf");
                 var out = new ByteArrayOutputStream()) {
                stream.transferTo(out);
                return out.toByteArray();
            } catch (IOException exception) {
                throw new AssertionError(exception);
            }
        }

        private static SubtitleRenderer renderer(SubtitleMarkup markup, MediaLimits limits) throws MediaException {
            var style = SubtitleStyle.builder(SubtitleFont.of(font())).size(0.1).build();
            return SubtitleRenderer.create(style, markup, new byte[0], List.of(), limits);
        }

        private static List<?> draw(SubtitleRenderer renderer, String text) throws MediaException {
            return renderer.render(List.of(SubtitleCue.of(0, 1_000_000, text)), 0, 400, 200);
        }

        @Test
        @DisplayName("bounds the masks by the pixel limit of the renderer")
        void masks() throws MediaException {
            var small = MediaLimits.builder().maxPixels(50).build();
            for (var markup : List.of(SubtitleMarkup.SUBRIP, SubtitleMarkup.ASS)) {
                assertFalse(draw(renderer(markup, MediaLimits.DEFAULT), "##").isEmpty());
                exceeds(Limit.PIXELS, 50, () -> draw(renderer(markup, small), "##"));
            }
        }

        @Test
        @DisplayName("bounds the points of an ASS drawing and the segments of an outline by the entry limit")
        void outlines() throws MediaException {
            var drawing = "{\\p1}m 0 0" + " l 10 0 10 10 0 10 0 0".repeat(10);
            assertFalse(draw(renderer(SubtitleMarkup.ASS, entries(1000)), drawing).isEmpty());
            exceeds(Limit.ENTRIES, 20, () -> draw(renderer(SubtitleMarkup.ASS, entries(20)), drawing));
        }

        @Test
        @DisplayName("clips text far larger than the picture to what can reach it")
        void clipped() throws MediaException {
            var huge = "{\\an5\\pos(192,144)\\fs40000\\bord0\\shad0}#";
            assertFalse(draw(renderer(SubtitleMarkup.ASS, MediaLimits.builder().maxPixels(404 * 204).build()), huge)
                    .isEmpty());
        }

        @Test
        @DisplayName("bounds the fonts of a collection, and reads a font within the limits of its source")
        void fonts() throws IOException, MediaException, InterruptedException {
            var font = font();
            var collection = ByteBuffer.allocate(12 + 4 * 3 + font.length);
            collection.putInt(0x74746366).putInt(0x00010000).putInt(3);
            for (var face = 0; face < 3; face++) {
                collection.putInt(24);
            }
            collection.put(font);
            // the table offsets of the embedded font count from the start of the collection
            var tables = collection.getShort(24 + 4);
            for (var table = 0; table < tables; table++) {
                var at = 24 + 12 + 16 * table + 8;
                collection.putInt(at, collection.getInt(at) + 24);
            }
            assertEquals(3, SubtitleFont.allOf(collection.array(), entries(1 << 12)).size());
            exceeds(Limit.ENTRIES, 2, () -> SubtitleFont.allOf(collection.array(), entries(2)));
            exceeds(Limit.BYTES, 10_000, () -> SubtitleFont.allOf(collection.array(),
                    MediaLimits.builder().maxBytes(10_000).build()));
            var tight = MediaLimits.builder().maxBytes(font.length - 1).build();
            exceeds(Limit.BYTES, font.length - 1, () -> SubtitleFont.read(MediaSource.of(font), tight));
            assertEquals(SubtitleFont.of(font).fullName(), SubtitleFont.read(MediaSource.of(font), MediaLimits.DEFAULT)
                    .fullName());
        }
    }
}

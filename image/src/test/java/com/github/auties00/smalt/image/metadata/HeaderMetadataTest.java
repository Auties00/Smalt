package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifValue;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.image.PictureDump;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.github.auties00.smalt.image.metadata.TiffStructure.Field;
import static com.github.auties00.smalt.image.metadata.TiffStructure.ints;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the PNG raw IPTC profile exiftool reads and writes, the TIFF text entries of IFD0 as exiftool sees them,
 * and the removal of metadata from the TIFF pages after IFD0.
 */
@DisplayName("header metadata of the other formats")
class HeaderMetadataTest {
    private static byte[] vector(String name) throws IOException {
        return Files.readAllBytes(Conformance.vector(name));
    }

    /** {@return the value exiftool prints for one tag, or null when it prints none} */
    private static String exiftool(String file, String tag) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1),
                List.of("-b", "-charset", "UTF8", "-" + tag, file)), StandardCharsets.UTF_8);
        return output.isEmpty() ? null : output;
    }

    @Nested
    @DisplayName("PNG raw IPTC profile")
    class PngIptc {
        @Test
        @DisplayName("reads the IPTC exiftool writes and writes IPTC exiftool reads")
        void roundTrip() throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var png = MetadataSupport.png();
            var tagged = MetadataSupport.exiftoolWrite("iptc.png", png, List.of("-IPTC:Keywords=alpha",
                    "-IPTC:Keywords=beta", "-IPTC:City=Milano"));
            var read = ImageMetadata.read(tagged);
            assertEquals(List.of("alpha", "beta"), read.iptc().orElseThrow().strings(IptcData.Field.KEYWORDS));
            assertFalse(read.text().containsKey(PngFile.IPTC_KEYWORD));
            assertTrue(read.hasLocation());

            var iptc = IptcData.of(List.of(new IptcData.DataSet(1, 90, new byte[]{0x1B, 0x25, 0x47}),
                    new IptcData.DataSet(2, 25, "gamma".getBytes(StandardCharsets.UTF_8)),
                    new IptcData.DataSet(2, 80, "Ada".getBytes(StandardCharsets.UTF_8))));
            var written = ImageMetadataEditor.apply(png, ImageMetadataEdit.builder().iptc(iptc).build());
            var tags = MetadataSupport.exiftoolRead(written, "written-iptc.png");
            assertEquals("gamma", tags.get("IPTC:Keywords"));
            assertEquals("Ada", tags.get("IPTC:By-line"));
            assertEquals(iptc, ImageMetadata.read(written).iptc().orElseThrow());
            assertArrayEquals(MetadataSupport.pngImageData(png), MetadataSupport.pngImageData(written));

            var replaced = ImageMetadataEditor.apply(tagged, ImageMetadataEdit.builder().iptc(iptc).build());
            assertEquals(iptc, ImageMetadata.read(replaced).iptc().orElseThrow());
            var removed = ImageMetadataEditor.apply(tagged, ImageMetadataEdit.builder().removeIptc().build());
            assertTrue(ImageMetadata.read(removed).iptc().isEmpty());
            assertNull(MetadataSupport.exiftoolRead(removed, "removed-iptc.png").get("IPTC:Keywords"));
            var withText = ImageMetadataEditor.apply(tagged, ImageMetadataEdit.builder().text(Map.of("Author", "x"))
                    .build());
            assertEquals(read.iptc(), ImageMetadata.read(withText).iptc());
        }

        @Test
        @DisplayName("reads a bare IIM profile, as ImageMagick writes it")
        void bareProfile() throws IOException, MediaException, InterruptedException {
            var iim = IptcData.of(List.of(new IptcData.DataSet(2, 5, "title".getBytes(StandardCharsets.UTF_8))));
            var bytes = iim.toBytes();
            var hex = new StringBuilder("\niptc\n").append(String.format("%8d", bytes.length)).append('\n');
            for (var b : bytes) {
                hex.append(String.format("%02x", b & 0xFF));
            }
            hex.append('\n');
            var png = ImageMetadataEditor.apply(MetadataSupport.png(), ImageMetadataEdit.builder()
                    .text(Map.of(PngFile.IPTC_KEYWORD, hex.toString())).build());
            assertEquals(iim, ImageMetadata.read(png).iptc().orElseThrow());
        }
    }

    @Nested
    @DisplayName("TIFF text and pages")
    class TiffText {
        @Test
        @DisplayName("reads and writes the image description and the ASCII entries of IFD0 as exiftool sees them")
        void text() throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var tiff = TiffStructure.build(true, false, List.of(List.of(Field.ascii(270, "a description"),
                    Field.ascii(0x013B, "Ada Lovelace"), Field.ascii(305, "Smalt"))));
            var metadata = ImageMetadata.read(tiff);
            assertEquals(List.of("a description"), metadata.comments());
            assertEquals(Map.of("Artist", "Ada Lovelace", "Software", "Smalt"), metadata.text());
            var edited = ImageMetadataEditor.apply(tiff, ImageMetadataEdit.builder()
                    .comments(List.of("one", "two"))
                    .text(Map.of("Artist", "Grace Hopper", "Copyright", "public domain"))
                    .build());
            var tags = MetadataSupport.exiftoolRead(edited, "text.tif");
            assertEquals("one\ntwo", exiftool(MetadataSupport.directory().resolve("text.tif").toString(),
                    "IFD0:ImageDescription"));
            assertEquals("Grace Hopper", tags.get("IFD0:Artist"));
            assertEquals("public domain", tags.get("IFD0:Copyright"));
            assertNull(tags.get("IFD0:Software"));
            assertEquals(MetadataSupport.exiftoolWarnings(tiff, "text-input.tif"), MetadataSupport.exiftoolWarnings(edited,
                    "text.tif"));
            var read = ImageMetadata.read(edited);
            assertEquals(List.of("one\ntwo"), read.comments());
            assertEquals(Map.of("Artist", "Grace Hopper", "Copyright", "public domain"), read.text());
            assertThrows(MediaException.Unsupported.class, () -> ImageMetadataEditor.apply(tiff,
                    ImageMetadataEdit.builder().text(Map.of("Author", "x")).build()));
            var exiftoolWritten = MetadataSupport.exiftoolWrite("exiftool-text.tif", tiff,
                    List.of("-IFD0:ImageDescription=from exiftool", "-IFD0:HostComputer=box"));
            var fromExiftool = ImageMetadata.read(exiftoolWritten);
            assertEquals(List.of("from exiftool"), fromExiftool.comments());
            assertEquals("box", fromExiftool.text().get("HostComputer"));
        }

        @Test
        @DisplayName("removes the XMP, IPTC, GPS and EXIF metadata of the pages after IFD0 too")
        void pages() throws IOException, MediaException, InterruptedException {
            var gps = Field.dir(TiffStructure.GPS, List.of(Field.ascii(1, "N"), Field.of(2, 5,
                    ints(true, 4, 45, 1, 30, 1, 0, 1))));
            var page2 = List.of(gps, Field.ascii(0x013B, "page artist"),
                    Field.of(TiffFile.XMP, 1, XmpPacket.parse(("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF "
                            + "xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"/></x:xmpmeta>")
                            .getBytes(StandardCharsets.UTF_8)).toBytes()),
                    Field.of(TiffFile.IPTC, 7, IptcData.of(List.of(new IptcData.DataSet(2, 90,
                            "Milan".getBytes(StandardCharsets.UTF_8)))).toBytes()));
            var tiff = TiffStructure.build(true, false, List.of(List.of(Field.ascii(0x013B, "first")), page2,
                    List.of(gps)));
            var pixels = pages(tiff);

            var located = ImageMetadataEditor.apply(tiff, ImageMetadataEdit.stripLocation());
            var parsed = TiffStructure.parse(located);
            assertEquals(3, parsed.pages().size());
            for (var page : parsed.pages()) {
                assertNull(page.find(TiffStructure.GPS));
            }
            assertNotNull(parsed.pages().get(1).find(0x013B));
            assertNotNull(parsed.pages().get(1).find(TiffFile.XMP));
            assertEquals(pixels, pages(located));

            var stripped = ImageMetadataEditor.apply(tiff, ImageMetadataEdit.stripAll());
            var strippedPages = TiffStructure.parse(stripped).pages();
            for (var page : strippedPages) {
                for (var tag : List.of(TiffStructure.GPS, 0x013B, TiffFile.XMP, TiffFile.IPTC)) {
                    assertNull(page.find(tag), "tag " + tag);
                }
            }
            assertEquals(pixels, pages(stripped));
            assertEquals(-1, indexOf(stripped, "Milan".getBytes(StandardCharsets.UTF_8), 0));
            assertEquals(-1, indexOf(stripped, "page artist".getBytes(StandardCharsets.UTF_8), 0));
            if (Oracle.find(Oracle.Tool.EXIFTOOL).isPresent()) {
                // stripping removes the page metadata exiftool warned about and adds no warning
                assertTrue(MetadataSupport.exiftoolWarnings(tiff, "pages-input.tif").containsAll(
                        MetadataSupport.exiftoolWarnings(stripped, "pages.tif")));
            }
            var kept = ImageMetadataEditor.apply(tiff, ImageMetadataEdit.builder().exif(ExifData.EMPTY
                    .with(ExifData.Directory.IFD0, 0x013B, new ExifValue.Ascii("new"))).build());
            assertNotNull(TiffStructure.parse(kept).pages().get(1).find(TiffStructure.GPS));
        }

        private static List<String> pages(byte[] tiff) throws IOException, MediaException, InterruptedException {
            var result = new ArrayList<String>();
            try (var reader = Images.openPages(MediaSource.of(tiff))) {
                for (var index = 0; index < reader.pageCount(); index++) {
                    result.add(PictureDump.picture(reader.read(index).picture()));
                }
            }
            return result;
        }

        private static int indexOf(byte[] data, byte[] pattern, int from) {
            outer:
            for (var i = from; i <= data.length - pattern.length; i++) {
                for (var j = 0; j < pattern.length; j++) {
                    if (data[i + j] != pattern[j]) {
                        continue outer;
                    }
                }
                return i;
            }
            return -1;
        }
    }
}

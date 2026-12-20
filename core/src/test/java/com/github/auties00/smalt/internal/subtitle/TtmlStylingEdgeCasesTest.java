package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the TTML 2 styling and structure that documents rarely use: the outline and shadow forms of
 * {@code tts:textOutline} and {@code tts:textShadow} (TTML 2, 10.2.45 and 10.2.47), quoted font families,
 * {@code tts:position} in one to four components, the document extent and cell resolution, styles and regions
 * without identifiers, agents and their names, {@code set} animation of regions and paragraphs, hidden and
 * undisplayed content, UTF-16 documents and encoding declarations, and the metadata a muxer writes into a document,
 * through comments, CDATA sections and self-closing heads.
 */
@DisplayName("TTML styling edge cases")
class TtmlStylingEdgeCasesTest {
    private static final String NAMESPACES = "xmlns=\"http://www.w3.org/ns/ttml\" "
            + "xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\" xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" "
            + "xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"";

    private static TtmlDocument parse(String document) throws MediaException.Malformed, MediaException.LimitExceeded {
        return TtmlDocument.parse(document.getBytes(StandardCharsets.UTF_8), MediaLimits.DEFAULT);
    }

    private static TtmlDocument body(String rootAttributes, String head, String content)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        return parse("<tt " + NAMESPACES + " " + rootAttributes + "><head>" + head + "</head><body><div>" + content
                + "</div></body></tt>");
    }

    private static List<String> timeline(TtmlDocument document) {
        var result = new ArrayList<String>();
        for (var cue : document.cues()) {
            result.add(cue.startMicros() + "-" + cue.endMicros() + ":" + cue.text().plain());
        }
        return result;
    }

    private static StyledText.Run run(TtmlDocument document, String text) {
        for (var cue : document.cues()) {
            for (var run : cue.text().runs()) {
                if (run.text().strip().equals(text)) {
                    return run;
                }
            }
        }
        throw new AssertionError("no run " + text + " in " + timeline(document));
    }

    private static String p(String attributes, String text) {
        return "<p begin=\"0s\" end=\"1s\" " + attributes + ">" + text + "</p>";
    }

    @Nested
    @DisplayName("text effects")
    class Effects {
        @Test
        @DisplayName("read outlines with and without a color, in every unit, and keep the inherited one otherwise")
        void outlines() throws Exception {
            var document = body("tts:extent=\"1920px 1080px\"", "",
                    p("tts:color=\"#00ff00\" tts:textOutline=\"red 2px\"", "a")
                            + p("tts:color=\"#00ff00\" tts:textOutline=\"10%\"", "b")
                            + p("tts:textOutline=\"0px\"", "c")
                            + p("tts:textOutline=\"nocolor 2px\"", "d")
                            + p("tts:textOutline=\"red 1px 2px 3px\"", "e")
                            + p("tts:textOutline=\"-1px\"", "f")
                            + p("tts:textOutline=\"wide\"", "g")
                            + p("tts:textOutline=\"none\"", "h")
                            + p("tts:textOutline=\"0.1em\"", "i"));
            var a = run(document, "a").outline();
            assertEquals(0xFFFF0000L, a.color());
            assertEquals(2.0 * StyledText.REFERENCE_HEIGHT / 1080, a.thickness(), 1e-9, "pixels of the extent");
            assertEquals(0xFF00FF00L, run(document, "b").outline().color(), "the text color by default");
            assertTrue(run(document, "b").outline().thickness() > 0);
            for (var text : List.of("c", "d", "e", "f", "g", "h")) {
                assertEquals(StyledText.Outline.NONE, run(document, text).outline(), text);
            }
            assertTrue(run(document, "i").outline().thickness() > 0);
        }

        @Test
        @DisplayName("read the first shadow, with a blur and a color, and keep the inherited one otherwise")
        void shadows() throws Exception {
            var document = body("", "",
                    p("tts:color=\"#0000ff\" tts:textShadow=\"1px 2px\"", "a")
                            + p("tts:textShadow=\"1px 2px 3px red, 4px 4px\"", "b")
                            + p("tts:textShadow=\"1px 2px rgba(0,255,0,255)\"", "c")
                            + p("tts:textShadow=\"1px\"", "d")
                            + p("tts:textShadow=\"x 2px\"", "e")
                            + p("tts:textShadow=\"1px 2px 3px red blue\"", "f")
                            + p("tts:textShadow=\"1px 2px nocolor\"", "g")
                            + p("tts:textShadow=\"none\"", "h")
                            + p("tts:textShadow=\"1em 2px\"", "i"));
            var a = run(document, "a").shadow();
            assertEquals(new StyledText.Shadow(0xFF0000FFL, 1, 2, 0), a);
            assertEquals(new StyledText.Shadow(0xFFFF0000L, 1, 2, 3), run(document, "b").shadow());
            assertEquals(0xFF00FF00L, run(document, "c").shadow().color());
            for (var text : List.of("d", "e", "f", "g", "h", "i")) {
                assertEquals(StyledText.Shadow.NONE, run(document, text).shadow(), text);
            }
        }

        @Test
        @DisplayName("read quoted families and skip the generic ones")
        void families() throws Exception {
            var document = body("", "", p("tts:fontFamily=\"monospace, 'Quoted Face'\"", "a")
                    + p("tts:fontFamily='\"Double\", serif'", "b")
                    + p("tts:fontFamily=\"Plain Face\"", "c"));
            assertEquals("Quoted Face", run(document, "a").font());
            assertEquals("Double", run(document, "b").font());
            assertEquals("Plain Face", run(document, "c").font());
        }

        @Test
        @DisplayName("hide hidden and undisplayed spans, and keep the visible ones")
        void visibility() throws Exception {
            var document = body("", "", p("", "a<span tts:visibility=\"hidden\">b</span>"
                    + "<span tts:display=\"none\">c</span>d\t\r\ne"));
            assertEquals(List.of("0-1000000:ad e"), timeline(document));
        }
    }

    @Nested
    @DisplayName("layout")
    class Layout {
        @Test
        @DisplayName("places regions by tts:position in one to four components, and ignores invalid positions")
        void positions() throws Exception {
            var head = "<layout>"
                    + "<region xml:id=\"one\" tts:position=\"center\" tts:extent=\"50% 20%\"/>"
                    + "<region xml:id=\"two\" tts:position=\"25% 75%\" tts:extent=\"50% 20%\"/>"
                    + "<region xml:id=\"three\" tts:position=\"right 10% bottom\" tts:extent=\"50% 20%\"/>"
                    + "<region xml:id=\"four\" tts:position=\"left 5% top 10%\" tts:extent=\"50% 20%\"/>"
                    + "<region xml:id=\"five\" tts:position=\"a b c d e\" tts:extent=\"50% 20%\"/>"
                    + "<region xml:id=\"six\" tts:position=\"x% y%\" tts:extent=\"50% 20%\"/>"
                    + "<region tts:position=\"center\"/>"
                    + "</layout>";
            var document = body("", head, p("region=\"one\"", "a") + p("region=\"two\"", "b")
                    + p("region=\"three\"", "c") + p("region=\"four\"", "d") + p("region=\"five\"", "e")
                    + p("region=\"six\"", "f"));
            assertEquals(6, document.cues().size());
            var xs = new ArrayList<Double>();
            for (var cue : document.cues()) {
                xs.add(cue.text().x());
            }
            assertFalse(xs.get(0).equals(xs.get(3)), xs.toString());
            assertFalse(xs.get(1).equals(xs.get(2)), xs.toString());
        }

        @Test
        @DisplayName("reads the document extent and cell resolution, and ignores invalid ones")
        void parameters() throws Exception {
            var document = body("tts:extent=\"640px 480px\" ttp:cellResolution=\"40 20\"", "", p("", "a"));
            assertEquals(640, document.pixelWidth());
            assertEquals(480, document.pixelHeight());
            var invalid = body("tts:extent=\"100% 100%\" ttp:cellResolution=\"x 20\" "
                    + "ttp:frameRateMultiplier=\"0 1\" ttp:subFrameRate=\"-2\"", "", p("", "a"));
            assertEquals(0, invalid.pixelWidth());
            var cells = body("ttp:cellResolution=\"10 10\"", "", p("tts:fontSize=\"2c\"", "a"));
            assertEquals(StyledText.REFERENCE_HEIGHT / 5.0, run(cells, "a").size(), 1e-9,
                    "two cells of ten rows are a fifth of the height");
            var defaults = body("", "", p("tts:fontSize=\"2c\"", "a"));
            assertEquals(2.0 * StyledText.REFERENCE_HEIGHT / 15, run(defaults, "a").size(), 1e-9, "15 rows by default");
        }

        @Test
        @DisplayName("animates region styles and paragraph styles with set")
        void sets() throws Exception {
            var head = "<layout><region xml:id=\"r\" tts:origin=\"10% 10%\" tts:extent=\"80% 80%\">"
                    + "<style tts:color=\"#ff0000\"/>"
                    + "<set begin=\"1s\" end=\"2s\" tts:color=\"#00ff00\"/>"
                    + "<set begin=\"2s\" dur=\"1s\" tts:color=\"#0000ff\"/>"
                    + "<set tts:fontStyle=\"italic\"/>"
                    + "</region></layout>";
            var document = body("", head, "<p begin=\"0s\" end=\"4s\" region=\"r\">a"
                    + "<set begin=\"3s\" end=\"4s\" tts:fontWeight=\"bold\"/></p>");
            var colors = new ArrayList<Long>();
            for (var cue : document.cues()) {
                colors.add(cue.text().runs().getFirst().color());
            }
            assertTrue(colors.contains(0xFF00FF00L), colors.toString());
            assertTrue(colors.contains(0xFF0000FFL), colors.toString());
            assertTrue(document.cues().size() >= 3, timeline(document).toString());
        }

        @Test
        @DisplayName("reads styles, metadata and regions of the head, skipping those without identifiers")
        void head() throws Exception {
            var head = "<styling><style tts:color=\"#ff0000\"/><style xml:id=\"s\" tts:color=\"#00ff00\"/>"
                    + "<other/></styling>"
                    + "<metadata><ttm:title>Title</ttm:title><ttm:desc> </ttm:desc><ttm:agent xml:id=\"a1\" "
                    + "type=\"person\"><ttm:name type=\"full\">Ada</ttm:name></ttm:agent>"
                    + "<ttm:agent xml:id=\"a2\" type=\"person\"/></metadata>"
                    + "<ttm:copyright>Copyright</ttm:copyright>"
                    + "<layout><region tts:extent=\"50% 50%\"/><region xml:id=\"r\"/><foreign/></layout>";
            var document = body("", head, p("region=\"r\" style=\"s\" ttm:agent=\"a1\"", "a")
                    + p("region=\"r\" ttm:agent=\"a2\"", "b") + p("region=\"r\" ttm:agent=\" \"", "c")
                    + p("", "not in a region"));
            assertEquals(Map.of("title", "Title", "copyright", "Copyright"), document.metadata());
            assertEquals(0xFF00FF00L, run(document, "a").color());
            assertEquals("Ada", document.cues().getFirst().text().voice());
            assertEquals(3, document.cues().size());
        }
    }

    @Nested
    @DisplayName("documents")
    class Documents {
        @Test
        @DisplayName("rejects a root that is not a TTML tt element")
        void roots() {
            assertThrows(MediaException.Malformed.class, () -> parse("<html " + NAMESPACES + "><body/></html>"));
            assertThrows(MediaException.Malformed.class, () -> parse("<tt xmlns=\"urn:other\"><body/></tt>"));
            assertThrows(MediaException.Malformed.class, () -> TtmlMetadata.apply(
                    "<tt xmlns=\"urn:other\"/>".getBytes(StandardCharsets.UTF_8), Map.of("title", "x"),
                    MediaLimits.DEFAULT));
        }

        @Test
        @DisplayName("decodes UTF-16 documents, both byte orders, and the encoding of the XML declaration")
        void encodings() throws Exception {
            var text = "<tt " + NAMESPACES + "><body><div>" + p("", "\u00E9t\u00E9") + "</div></body></tt>";
            for (var charset : List.of(StandardCharsets.UTF_16BE, StandardCharsets.UTF_16LE)) {
                var bytes = ("\uFEFF" + text).getBytes(charset);
                assertEquals(bytes.length, TtmlDocument.documentLength(bytes));
                assertEquals("\u00E9t\u00E9", TtmlDocument.parse(bytes, MediaLimits.DEFAULT).cues().getFirst().text()
                        .plain());
            }
            var latin = ("<?xml version='1.0' encoding='ISO-8859-1'?>" + text).getBytes(StandardCharsets.ISO_8859_1);
            assertEquals("\u00E9t\u00E9", TtmlDocument.parse(latin, MediaLimits.DEFAULT).cues().getFirst().text()
                    .plain());
            var unknown = ("<?xml version=\"1.0\" encoding=\"no-such-charset\"?>" + text)
                    .getBytes(StandardCharsets.UTF_8);
            assertEquals("\u00E9t\u00E9", TtmlDocument.parse(unknown, MediaLimits.DEFAULT).cues().getFirst().text()
                    .plain());
            var mixed = ("<?xml version=\"1.0\" encoding='UTF-8'?>" + text).getBytes(StandardCharsets.UTF_8);
            assertEquals(1, TtmlDocument.parse(mixed, MediaLimits.DEFAULT).cues().size());
            assertTrue(TtmlDocument.isSignature("<?xml version=\"1.0\"?><!-- c --><tt:tt>"));
            assertFalse(TtmlDocument.isSignature("<?xml version=\"1.0\""));
            assertFalse(TtmlDocument.isSignature("<!-- open"));
            assertFalse(TtmlDocument.isSignature("text"));
            assertFalse(TtmlDocument.isSignature(""));
        }

        @Test
        @DisplayName("writes metadata into heads of every form, keeping comments, CDATA and the declaration")
        void metadata() throws Exception {
            var values = Map.of("title", "New", "desc", "Description");
            var selfClosing = new String(TtmlMetadata.apply(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!-- a comment --><?xml-stylesheet href=\"a.css\"?><tt " + NAMESPACES + "><head/><body><div><![CDATA[x<y]]>"
                    + "</div></body></tt>").getBytes(StandardCharsets.UTF_8), values, MediaLimits.DEFAULT),
                    StandardCharsets.UTF_8);
            assertTrue(selfClosing.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"), selfClosing);
            assertTrue(selfClosing.contains("<!-- a comment -->"), selfClosing);
            assertTrue(selfClosing.contains("<![CDATA[x<y]]>"), selfClosing);
            var parsed = TtmlDocument.parse(selfClosing, MediaLimits.DEFAULT);
            assertEquals(values, parsed.metadata());
            assertThrows(MediaException.Malformed.class, () -> TtmlMetadata.apply(("<!DOCTYPE tt><tt " + NAMESPACES
                    + "/>").getBytes(StandardCharsets.UTF_8), values, MediaLimits.DEFAULT));
            var bare = new String(TtmlMetadata.apply(("<tt " + NAMESPACES + "/>").getBytes(StandardCharsets.UTF_8),
                    values, MediaLimits.DEFAULT), StandardCharsets.UTF_8);
            assertEquals(values, TtmlDocument.parse(bare, MediaLimits.DEFAULT).metadata());
            var bom = new String(TtmlMetadata.apply(("\uFEFF<tt " + NAMESPACES + "><body/></tt>")
                    .getBytes(StandardCharsets.UTF_8), values, MediaLimits.DEFAULT), StandardCharsets.UTF_8);
            assertEquals(values, TtmlDocument.parse(bom, MediaLimits.DEFAULT).metadata());
            var replaced = new String(TtmlMetadata.apply(("<tt " + NAMESPACES + "><head><metadata>"
                    + "<ttm:title>Old</ttm:title></metadata><ttm:desc>Old desc</ttm:desc><styling/></head>"
                    + "<body title=\"a>b\"/></tt>").getBytes(StandardCharsets.UTF_8), Map.of("title", "New"),
                    MediaLimits.DEFAULT), StandardCharsets.UTF_8);
            assertFalse(replaced.contains("Old"), replaced);
            assertEquals(Map.of("title", "New"), TtmlDocument.parse(replaced, MediaLimits.DEFAULT).metadata());
            var latin = TtmlMetadata.apply(("<?xml version='1.0' encoding='ISO-8859-1'?><tt " + NAMESPACES
                    + "><body/></tt>").getBytes(StandardCharsets.ISO_8859_1), Map.of("title", "\u00E9"),
                    MediaLimits.DEFAULT);
            assertEquals("\u00E9", TtmlDocument.parse(latin, MediaLimits.DEFAULT).title());
            var images = ("<tt " + NAMESPACES + "><body/></tt>").getBytes(StandardCharsets.UTF_8);
            var withPng = new byte[images.length + 8];
            System.arraycopy(images, 0, withPng, 0, images.length);
            System.arraycopy(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}, 0, withPng,
                    images.length, 8);
            var kept = TtmlMetadata.apply(withPng, Map.of("title", "T"), MediaLimits.DEFAULT);
            assertEquals((byte) 0x89, kept[kept.length - 8], "the images after the document are kept");
        }
    }
}

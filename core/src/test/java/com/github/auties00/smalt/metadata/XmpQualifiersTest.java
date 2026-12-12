package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.xml.XmlReader;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers XMP qualifiers other than {@code xml:lang} (ISO 16684-1 sections 6.3 and 7.8): every RDF form of a
 * qualified value, the canonical serialization round trip, and exiftool reading the qualifiers Smalt writes.
 */
@DisplayName("XMP qualifiers")
class XmpQualifiersTest {
    private static final String XMPIDQ = "http://ns.adobe.com/xmp/Identifier/qual/1.0/";
    private static final String EX = "http://example.com/ns/";

    private static final String PACKET = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/"
              xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmlns:xmpidq="http://ns.adobe.com/xmp/Identifier/qual/1.0/"
              xmlns:ex="http://example.com/ns/">
             <xmp:Identifier><rdf:Bag>
              <rdf:li rdf:parseType="Resource"><rdf:value>978-3-16</rdf:value><xmpidq:Scheme>ISBN</xmpidq:Scheme></rdf:li>
              <rdf:li>plain</rdf:li>
             </rdf:Bag></xmp:Identifier>
             <dc:source xml:lang="en" rdf:parseType="Resource"><rdf:value>Archive</rdf:value><ex:note>scanned</ex:note></dc:source>
             <ex:described><rdf:Description><rdf:value>nested</rdf:value><ex:origin>scan</ex:origin></rdf:Description></ex:described>
             <ex:attributes rdf:value="short" ex:unit="mm"/>
             <ex:list rdf:parseType="Resource"><rdf:value><rdf:Seq><rdf:li>a</rdf:li></rdf:Seq></rdf:value><ex:kind>letters</ex:kind></ex:list>
             <ex:shape rdf:parseType="Resource"><rdf:value rdf:parseType="Resource"><ex:w>2</ex:w></rdf:value><ex:units>cm</ex:units></ex:shape>
            </rdf:Description></rdf:RDF></x:xmpmeta>
            """;

    private static XmpProperty qualifier(String namespace, String name, String value) {
        return new XmpProperty(namespace, name, XmpValue.text(value));
    }

    private static void assertQualified(XmpPacket packet) {
        var identifiers = assertInstanceOf(XmpValue.Array.class, packet.get(XmpPacket.XMP, "Identifier").orElseThrow());
        assertEquals(new XmpValue.Text("978-3-16", null, List.of(qualifier(XMPIDQ, "Scheme", "ISBN"))),
                identifiers.items().getFirst());
        assertEquals(XmpValue.text("plain"), identifiers.items().get(1));
        assertEquals(new XmpValue.Text("Archive", "en", List.of(qualifier(EX, "note", "scanned"))),
                packet.get(XmpPacket.DC, "source").orElseThrow());
        assertEquals(new XmpValue.Text("nested", null, List.of(qualifier(EX, "origin", "scan"))),
                packet.get(EX, "described").orElseThrow());
        assertEquals(new XmpValue.Text("short", null, List.of(qualifier(EX, "unit", "mm"))),
                packet.get(EX, "attributes").orElseThrow());
        assertEquals(new XmpValue.Array(XmpValue.Array.Kind.ORDERED, List.of(XmpValue.text("a")),
                List.of(qualifier(EX, "kind", "letters"))), packet.get(EX, "list").orElseThrow());
        assertEquals(new XmpValue.Struct(List.of(qualifier(EX, "w", "2")), List.of(qualifier(EX, "units", "cm"))),
                packet.get(EX, "shape").orElseThrow());
        assertEquals("Archive", packet.text(XmpPacket.DC, "source").orElseThrow());
    }

    @Test
    @DisplayName("reads the qualifiers of every RDF form of a qualified value")
    void parse() throws MediaException {
        assertQualified(XmpPacket.parse(PACKET.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("keeps the qualifiers through the canonical serialization")
    void roundTrip() throws MediaException {
        var packet = XmpPacket.parse(PACKET.getBytes(StandardCharsets.UTF_8));
        var rewritten = XmpPacket.parse(packet.toBytes());
        assertQualified(rewritten);
        assertEquals(packet, rewritten);
    }

    @Test
    @DisplayName("refuses xml:lang as a qualifier, the language of a text")
    void language() {
        var lang = qualifier(XmlReader.XML_NAMESPACE, "lang", "en");
        assertThrows(IllegalArgumentException.class, () -> new XmpValue.Text("x", null, List.of(lang)));
        assertThrows(IllegalArgumentException.class, () -> XmpValue.ordered("a").withQualifiers(List.of(lang)));
    }

    @Test
    @DisplayName("exiftool reads the qualifiers Smalt writes")
    void exiftool() throws IOException, MediaException {
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var packet = XmpPacket.parse(PACKET.getBytes(StandardCharsets.UTF_8));
        var file = Files.createTempFile("qualifiers", ".xmp");
        try {
            Files.write(file, packet.toBytes());
            var json = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1),
                    List.of("-j", "-xmp:all", file.toString())), StandardCharsets.UTF_8);
            assertTrue(json.contains("\"IdentifierScheme\": \"ISBN\""), json);
            assertTrue(json.contains("\"SourceNote\": \"scanned\""), json);
            assertTrue(json.contains("\"Source\": \"Archive\""), json);
        } finally {
            Files.deleteIfExists(file);
        }
    }
}

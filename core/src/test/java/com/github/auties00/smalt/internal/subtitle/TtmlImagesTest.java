package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the images of TTML documents: the TTML 2 {@code image} element (10.1.1) with a source that names an embedded
 * {@code image} or {@code data} resource (8.2), a {@code data:} URI (RFC 2397) in base64 or percent-encoded, or an
 * external reference; the SMPTE-TT {@code backgroundImage} of SMPTE ST 2052-1 in its 2010 and 2013 namespaces; and
 * the images left out: hidden, undisplayed or transparent ones, those of a missing region or resource, those whose
 * resource is not base64, and those outside their region's active interval.
 */
@DisplayName("TTML images")
class TtmlImagesTest {
    private static final String NAMESPACES = "xmlns=\"http://www.w3.org/ns/ttml\" "
            + "xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\" xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" "
            + "xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"";

    private static TtmlDocument parse(String document) throws MediaException.Malformed, MediaException.LimitExceeded {
        return TtmlDocument.parse(document.getBytes(StandardCharsets.UTF_8), MediaLimits.DEFAULT);
    }

    private static List<String> sources(TtmlDocument document) {
        var result = new ArrayList<String>();
        for (var image : document.images()) {
            result.add(image.reference() != null ? image.reference() : java.util.HexFormat.of().formatHex(image.data()));
        }
        return result;
    }

    @Test
    @DisplayName("reads TTML 2 images from embedded resources, data URIs and external references")
    void ttml2() throws Exception {
        var document = parse("<tt " + NAMESPACES + " tts:extent=\"100px 100px\"><head><resources>"
                + "<image xml:id=\"r1\"><data encoding=\"base64\">AQID</data></image>"
                + "<data xml:id=\"d1\">BAUG</data>"
                + "<image xml:id=\"r2\"><source><data>CgsM</data></source></image>"
                + "<image xml:id=\"empty\"><source/></image>"
                + "<data xml:id=\"bad\">!!!</data>"
                + "</resources></head><body><div begin=\"0s\" end=\"1s\">"
                + "<image src=\"#r1\"/><image src=\"#d1\" tts:extent=\"10px 20px\"/><image src=\"#r2\"/>"
                + "<image src=\"data:image/png;base64,BwgJ\"/><image src=\"DATA:,%41%42\"/>"
                + "<image src=\"data:nocomma\"/><image src=\"#missing\"/><image src=\"#empty\"/><image src=\"#bad\"/>"
                + "<image src=\"https://example.com/a.png\"/><image src=\" \"/><image/>"
                + "</div></body></tt>");
        // the resource of characters outside the base64 alphabet decodes, as MIME base64 does, to no bytes
        assertEquals(List.of("010203", "040506", "0a0b0c", "070809", "4142", "", "https://example.com/a.png"),
                sources(document));
        var sized = document.images().get(1);
        assertEquals(0.1, sized.width(), 1e-9);
        assertEquals(0.2, sized.height(), 1e-9);
        var whole = document.images().getFirst();
        assertEquals(1, whole.width(), 1e-9, "the default region is the root container");
        assertEquals(0, whole.startMicros());
        assertEquals(1_000_000, whole.endMicros());
        assertEquals(-1, document.images().getLast().subsample());
    }

    @Test
    @DisplayName("reads SMPTE-TT background images of both namespaces and skips none and empty ones")
    void smpte() throws Exception {
        for (var namespace : List.of("http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt",
                "http://www.smpte-ra.org/schemas/2052-1/2013/smpte-tt")) {
            var document = parse("<tt " + NAMESPACES + " xmlns:smpte=\"" + namespace + "\"><head><metadata>"
                    + "<smpte:image xml:id=\"s1\" imagetype=\"PNG\" encoding=\"Base64\">AQID</smpte:image>"
                    + "<smpte:image imagetype=\"PNG\">BAUG</smpte:image>"
                    + "</metadata></head><body>"
                    + "<div begin=\"0s\" end=\"1s\" smpte:backgroundImage=\"#s1\"/>"
                    + "<div begin=\"1s\" end=\"2s\" smpte:backgroundImage=\"none\"/>"
                    + "<div begin=\"2s\" end=\"3s\" smpte:backgroundImage=\"\"/>"
                    + "<div begin=\"3s\" end=\"3s\" smpte:backgroundImage=\"#s1\"/>"
                    + "<div begin=\"4s\" end=\"5s\" backgroundImage=\"#s1\"/>"
                    + "</body></tt>");
            assertEquals(List.of("010203"), sources(document), namespace);
        }
    }

    @Test
    @DisplayName("leaves out images that are hidden, undisplayed, transparent, of a missing region or inactive")
    void hidden() throws Exception {
        var document = parse("<tt " + NAMESPACES + "><head><layout>"
                + "<region xml:id=\"r\" tts:origin=\"10% 20%\" tts:extent=\"30% 40%\"/>"
                + "<region xml:id=\"late\" begin=\"5s\" end=\"6s\"/>"
                + "</layout></head><body>"
                + "<div begin=\"0s\" end=\"1s\" region=\"r\"><image src=\"data:,a\"/></div>"
                + "<div begin=\"0s\" end=\"1s\" region=\"r\" tts:visibility=\"hidden\"><image src=\"data:,b\"/></div>"
                + "<div begin=\"0s\" end=\"1s\" region=\"r\" tts:display=\"none\"><image src=\"data:,c\"/></div>"
                + "<div begin=\"0s\" end=\"1s\" region=\"r\" tts:opacity=\"0\"><image src=\"data:,d\"/></div>"
                + "<div begin=\"0s\" end=\"1s\" region=\"nowhere\"><image src=\"data:,e\"/></div>"
                + "<div begin=\"0s\" end=\"1s\"><image src=\"data:,f\"/></div>"
                + "<div begin=\"0s\" end=\"1s\" region=\"late\"><image src=\"data:,g\"/></div>"
                + "<div begin=\"0s\" end=\"1s\" region=\"r\"><image src=\"data:,%zz\"/></div>"
                + "</body></tt>");
        assertEquals(List.of("61"), sources(document));
        var image = document.images().getFirst();
        assertEquals(0.1, image.x(), 1e-9);
        assertEquals(0.2, image.y(), 1e-9);
        assertEquals(0.3, image.width(), 1e-9);
        assertEquals(0.4, image.height(), 1e-9);
        assertNull(image.reference());
        assertTrue(!image.forced());
        assertArrayEquals(new byte[]{'a'}, image.data());
    }

    @Test
    @DisplayName("numbers the sample resources of the image profile, and rejects other numbers")
    void subsamples() throws Exception {
        var document = parse("<tt " + NAMESPACES + "><body><div begin=\"0s\" end=\"1s\">"
                + "<image src=\"urn:mpeg:14496-30:subs:2\"/><image src=\"urn:mpeg:14496-30:subs:0\"/>"
                + "<image src=\"urn:mpeg:14496-30:subs:1.5\"/><image src=\"urn:mpeg:14496-30:subs:x\"/>"
                + "</div></body></tt>");
        var numbers = new ArrayList<Integer>();
        for (var image : document.images()) {
            numbers.add(image.subsample());
        }
        assertEquals(List.of(2, -1, -1, -1), numbers);
    }
}

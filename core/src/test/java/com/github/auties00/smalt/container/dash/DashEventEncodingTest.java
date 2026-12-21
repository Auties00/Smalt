package com.github.auties00.smalt.container.dash;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers the {@code contentEncoding} of a manifest's events (ISO/IEC 23009-1 clause 5.10.2.2): base64 message data,
 * in the element's text or in the deprecated {@code messageData} attribute, is decoded.
 */
@DisplayName("DASH event content encoding")
class DashEventEncodingTest {
    @Test
    @DisplayName("decodes the base64 message data of an event, and keeps the text of one without an encoding")
    void base64() throws Exception {
        var text = """
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S"><Period>\
                <EventStream schemeIdUri="https://aomedia.org/emsg/ID3" timescale="1000">\
                <Event presentationTime="100" id="1" contentEncoding="base64">SUQzBAD/AQ==</Event>\
                <Event presentationTime="200" id="2" contentEncoding="base64" messageData="AAEC"/>\
                <Event presentationTime="300" id="3">SUQz</Event>\
                </EventStream>\
                <AdaptationSet><Representation id="a" mimeType="audio/mp4"><BaseURL>a.mp4</BaseURL></Representation>\
                </AdaptationSet></Period></MPD>""";
        var events = DashManifest.parse(text).events();
        assertEquals(3, events.size(), events.toString());
        assertArrayEquals(new byte[]{'I', 'D', '3', 4, 0, (byte) 0xFF, 1}, events.get(0).messageData());
        assertArrayEquals(new byte[]{0, 1, 2}, events.get(1).messageData());
        assertEquals(List.of("SUQz"), List.of(new String(events.get(2).messageData(), StandardCharsets.UTF_8)));
    }
}

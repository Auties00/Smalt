package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.SimpleText;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleDecoder;
import com.github.auties00.smalt.subtitle.SubtitleEncoder;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleReader;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the plain text tracks of ISO base media files: the simple text ({@code stxt}) and text subtitle
 * ({@code sbtt}) sample entries of ISO/IEC 14496-12 (clauses 12.5 and 12.6) and ISO/IEC 14496-30.
 *
 * <p>The MPEG file format conformance file {@code 20_stxt.mp4} is read against the GPAC box dump published with it
 * (entry type, handler, MIME type, {@code txtC} configuration, sample sizes and times). Tracks Smalt writes are read
 * back by Smalt, by ffprobe (which reports the entry type and every sample's time, duration and bytes) and, where it
 * is installed, by GPAC's MP4Box through the container validators of the test kit.
 */
@DisplayName("Plain text (stxt, sbtt) tracks")
class PlainTextTracksTest {
    private static final List<SubtitleCue> CUES = List.of(
            SubtitleCue.of(500_000, 1_500_000, "Fish & chips, 1 < 2"),
            SubtitleCue.of(1_500_000, 2_250_000, "Two\nlines"),
            SubtitleCue.of(3_000_000, 4_000_000, "Ünïcödé — 中文"));

    @Test
    @DisplayName("reads the stxt tracks of the conformance file as the GPAC dump describes them")
    @SuppressWarnings("unchecked")
    void conformanceFile() throws Exception {
        var file = Conformance.vector("mpegff-20_stxt.mp4");
        var dump = GpacDump.json(Files.readString(Conformance.vector("mpegff-20_stxt_gpac.json"),
                StandardCharsets.UTF_8));
        var moov = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) dump).get("IsoMediaFile"))
                .get("MovieBox");
        var traks = (List<Object>) moov.get("TrackBox");
        var samples = GpacDump.parse(List.of(Files.readString(Conformance.vector("mpegff-20_stxt_gpac.json"),
                StandardCharsets.UTF_8)));
        var demuxed = ContainerProbe.demux(file, Containers::openDemuxer);
        assertEquals(traks.size(), demuxed.tracks().size());
        for (var index = 0; index < traks.size(); index++) {
            var trak = (Map<String, Object>) traks.get(index);
            var media = (Map<String, Object>) trak.get("MediaBox");
            var handler = (String) ((Map<String, Object>) media.get("HandlerBox")).get("@hdlrType");
            var stsd = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) media
                    .get("MediaInformationBox")).get("SampleTableBox")).get("SampleDescriptionBox");
            var entry = (Map<String, Object>) stsd.get("SimpleTextSampleEntryBox");
            var config = (Map<String, Object>) entry.get("TextConfigBox");
            var track = assertInstanceOf(DataTrack.class, demuxed.tracks().get(index));
            assertEquals(Codec.DATA, track.codec());
            assertEquals(entry.get("@Type"), track.format().orElseThrow());
            assertEquals(handler, track.handler().orElseThrow());
            assertTrue(SimpleText.isEntry(track));
            var parsed = SimpleText.parse(track.codecConfig().orElseThrow());
            assertNotNull(parsed);
            assertEquals("", parsed.contentEncoding());
            assertEquals(entry.get("@mime_type"), parsed.mimeFormat());
            // the box holds CR LF line breaks, the last just before its terminator; GPAC's XML dump turns them into
            // line feeds (XML end-of-line handling) and trims the last one
            assertEquals(config == null ? null : config.get("#text") + "\n",
                    parsed.textConfig() == null ? null : parsed.textConfig().replace("\r\n", "\n"));
            assertTrue(parsed.textConfig() == null || parsed.textConfig().endsWith("/>\r\n"), parsed.textConfig());
            // the samples are SVG scene updates, not text: the subtitle decoder refuses them by their MIME type
            var refusal = assertThrows(IllegalArgumentException.class, () -> new SubtitleDecoder(track));
            assertTrue(refusal.getMessage().contains("image/svg+xml"), refusal.getMessage());
            var expected = samples.track((int) Long.parseLong((String) ((Map<String, Object>) trak
                    .get("TrackHeaderBox")).get("@TrackID")));
            var packets = demuxed.packetsOf(track);
            assertEquals(expected.samples().size(), packets.size());
            var time = 0L;
            for (var sample = 0; sample < packets.size(); sample++) {
                assertEquals(expected.samples().get(sample)[0], packets.get(sample).data().length, "size " + sample);
                assertEquals(time, packets.get(sample).dts(), "time " + sample);
                time += expected.samples().get(sample)[1];
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"sbtt", "stxt"})
    @DisplayName("writes plain text tracks that Smalt and ffprobe read back with every cue")
    void roundTrip(String format) throws Exception {
        var track = SubtitleEncoder.plainTextTrack(format, 1);
        var packets = encode(track);
        for (Throwing.Function<MediaSink, Muxer> factory : List.<Throwing.Function<MediaSink, Muxer>>of(Mp4Muxer::new,
                sink -> new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.builder().fragmentMicros(1_000_000)
                        .build()))) {
            var output = MuxSupport.toMemory(List.of(track), packets, factory);
            assertEquals(format.equals("sbtt") ? "subt/sthd" : "text/nmhd", handler(output));
            var entry = entry(output, format);
            assertEquals(Arrays.toString(SimpleText.config(new SimpleText.Entry("", "text/plain", null))),
                    Arrays.toString(entry), "entry fields after the data reference index");
            var demuxed = MuxSupport.demux(output);
            var read = assertInstanceOf(DataTrack.class, demuxed.tracks().getFirst());
            assertEquals(format, read.format().orElseThrow());
            assertEquals(format.equals("sbtt") ? "subt" : "text", read.handler().orElseThrow());
            assertTrue(SimpleText.isPlainText(read));
            assertEquals(CUES, decode(read, demuxed.packetsOf(read), SubtitleMarkup.SUBRIP));
            var path = MuxSupport.save("plain-text-" + format + "-" + ContainerProbe.crc32(output).replace(':', '-')
                    + ".mp4", output);
            assertEquals(CUES, readAll(path));
            Oracle.assume(Oracle.Tool.FFPROBE);
            var probe = ContainerProbe.probe(path);
            var stream = probe.streams().getFirst();
            assertEquals(format, stream.get("codec_tag_string"));
            var probed = new ArrayList<long[]>();
            for (var packet : probe.packetsOf(stream.index())) {
                probed.add(new long[]{packet.pts() * stream.timeBaseNumerator() * 1_000_000 / stream.timeBaseDenominator(),
                        packet.duration() * stream.timeBaseNumerator() * 1_000_000 / stream.timeBaseDenominator(),
                        packet.size()});
            }
            var written = new ArrayList<long[]>();
            for (var packet : demuxed.packetsOf(read)) {
                written.add(new long[]{read.timeBase().rescale(packet.pts(), Rational.MICROSECONDS),
                        read.timeBase().rescale(packet.duration(), Rational.MICROSECONDS), packet.data().length});
            }
            assertEquals(written.stream().map(Arrays::toString).toList(), probed.stream().map(Arrays::toString).toList(),
                    "ffprobe sample times, durations and sizes");
        }
    }

    @Test
    @DisplayName("cuts overlapping cues into samples of the texts shown together, a blank line in each gap")
    void overlaps() throws Exception {
        var track = SubtitleEncoder.plainTextTrack("sbtt", 1);
        var encoder = new SubtitleEncoder(track);
        var packets = List.of(encoder.encode(SubtitleCue.of(500_000, 1_500_000, "A"), SubtitleMarkup.SUBRIP),
                encoder.encode(SubtitleCue.of(1_000_000, 2_000_000, "B"), SubtitleMarkup.SUBRIP));
        var demuxed = MuxSupport.demux(MuxSupport.toMemory(List.of(track), packets, Mp4Muxer::new));
        var read = demuxed.tracks().getFirst();
        var samples = demuxed.packetsOf(read).stream().map(packet -> new String(packet.data(), StandardCharsets.UTF_8)
                + "@" + read.timeBase().rescale(packet.pts(), Rational.MICROSECONDS) + "+"
                + read.timeBase().rescale(packet.duration(), Rational.MICROSECONDS)).toList();
        assertEquals(List.of("\n@0+500000", "A@500000+500000", "A\nB@1000000+500000", "B@1500000+500000"), samples);
        assertEquals(List.of(SubtitleCue.of(500_000, 1_000_000, "A"), SubtitleCue.of(1_000_000, 1_500_000, "A\nB"),
                SubtitleCue.of(1_500_000, 2_000_000, "B")), decode(read, demuxed.packetsOf(read), SubtitleMarkup.SUBRIP));
    }

    @Test
    @DisplayName("decodes plain text into WebVTT and ASS with their reserved characters escaped")
    void otherMarkups() throws MediaException {
        var track = SubtitleEncoder.plainTextTrack("sbtt", 1);
        var packets = encode(track);
        var webVtt = decode(track, packets, SubtitleMarkup.WEBVTT);
        assertEquals("Fish &amp; chips, 1 &lt; 2", webVtt.getFirst().text());
        var ass = decode(track, packets, SubtitleMarkup.ASS);
        assertEquals("Two\\Nlines", ass.get(1).text());
    }

    @Test
    @DisplayName("refuses plain text tracks whose entry lacks its strings or encodes its samples")
    void refusals() {
        var builder = SubtitleEncoder.plainTextTrack("stxt", 1).toBuilder();
        var missing = builder.codecConfig(new byte[]{0}).build();
        var noStrings = assertThrows(IllegalArgumentException.class, () -> new SubtitleDecoder(missing));
        assertTrue(noStrings.getMessage().contains("content encoding and MIME type"), noStrings.getMessage());
        var encoded = builder.codecConfig(SimpleText.config(new SimpleText.Entry("gzip", "text/plain", null))).build();
        var encoding = assertThrows(IllegalArgumentException.class, () -> new SubtitleDecoder(encoded));
        assertTrue(encoding.getMessage().contains("gzip-encoded text/plain"), encoding.getMessage());
        assertThrows(IllegalArgumentException.class, () -> SubtitleEncoder.plainTextTrack("tx3g", 1));
        assertThrows(IllegalArgumentException.class, () -> MuxSupport.toMemory(List.of(missing), List.of(),
                Mp4Muxer::new));
    }

    @Test
    @DisplayName("reads the text of the entry's MIME parameters, a txtC box and UTF-16 samples")
    void entryFields() {
        var config = SimpleText.config(new SimpleText.Entry("", "text/plain; charset=utf-8", "header"));
        var parsed = SimpleText.parse(config);
        assertNotNull(parsed);
        assertTrue(parsed.plainText());
        assertEquals("header", parsed.textConfig());
        assertNull(SimpleText.parse(new byte[]{'a', 0}));
        var utf16 = "﻿Ab\r\nc".getBytes(StandardCharsets.UTF_16BE);
        assertEquals("Ab\nc", SimpleText.decode(utf16));
        assertEquals("", SimpleText.decode(new byte[0]));
    }

    private static List<Packet> encode(Track track) {
        var encoder = new SubtitleEncoder(track);
        var packets = new ArrayList<Packet>();
        for (var cue : CUES) {
            packets.add(encoder.encode(cue, SubtitleMarkup.SUBRIP));
        }
        return packets;
    }

    private static List<SubtitleCue> decode(Track track, List<Packet> packets, SubtitleMarkup markup)
            throws MediaException {
        var decoder = new SubtitleDecoder(track);
        var cues = new ArrayList<SubtitleCue>();
        for (var packet : packets) {
            cues.addAll(decoder.decodeAll(packet, markup));
        }
        return cues;
    }

    private static List<SubtitleCue> readAll(java.nio.file.Path path) throws IOException, MediaException,
            InterruptedException {
        try (var reader = SubtitleReader.open(MediaSource.of(path))) {
            var cues = new ArrayList<SubtitleCue>();
            for (var cue = reader.read(); cue != null; cue = reader.read()) {
                cues.add(cue);
            }
            return cues;
        }
    }

    /** Returns the handler type and media header of the only track, as {@code "hdlr/mhd"}. */
    private static String handler(byte[] file) {
        var mdia = box(file, "moov", "trak", "mdia");
        var hdlr = box(mdia, "hdlr");
        var minf = box(mdia, "minf");
        return new String(hdlr, 8, 4, StandardCharsets.ISO_8859_1) + "/"
                + new String(minf, 4, 4, StandardCharsets.ISO_8859_1);
    }

    /** Returns the fields of the only sample entry after its data reference index. */
    private static byte[] entry(byte[] file, String type) {
        var stsd = box(file, "moov", "trak", "mdia", "minf", "stbl", "stsd");
        var entries = Arrays.copyOfRange(stsd, 8, stsd.length);
        var entry = box(entries, type);
        return Arrays.copyOfRange(entry, 8, entry.length);
    }

    /** Returns the payload of the first box at a path of box types. */
    private static byte[] box(byte[] data, String... path) {
        var current = data;
        for (var type : path) {
            var buffer = ByteBuffer.wrap(current);
            byte[] found = null;
            for (var offset = 0; offset + 8 <= current.length && found == null; offset += buffer.getInt(offset)) {
                if (new String(current, offset + 4, 4, StandardCharsets.ISO_8859_1).equals(type)) {
                    found = Arrays.copyOfRange(current, offset + 8, offset + buffer.getInt(offset));
                }
            }
            assertNotNull(found, type);
            current = found;
        }
        return current;
    }
}

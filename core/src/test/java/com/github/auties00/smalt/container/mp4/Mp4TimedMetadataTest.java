package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the data tracks of the MP4 muxers: timed metadata ({@code metx}, ISO/IEC 14496-12 clause 12.3), QuickTime
 * metadata ({@code mebx}), GoPro metadata ({@code gpmd}) and other data entries copied from the files that hold them,
 * camera motion metadata ({@code camm}), and ID3 timed metadata from a transport stream.
 *
 * <p>A copied track must be written under the sample entry of the source, byte for byte, with the source's handler; ffprobe
 * must read the stream with the source's codec tag and the packets (payloads, timestamps and durations) it reads from
 * the source track, and Smalt the same track and packets back.
 */
@DisplayName("MP4 data tracks")
final class Mp4TimedMetadataTest {
    /**
     * A vector, the format of its data track, and the brand the copy is written with.
     */
    record Source(String vector, String format, Mp4MuxerOptions options) {
        @Override
        public String toString() {
            return vector + " " + format + " (" + options.brand() + ")";
        }
    }

    static List<Source> sources() {
        var sources = new ArrayList<Source>();
        for (var options : List.of(Mp4MuxerOptions.mp4(), Mp4MuxerOptions.quickTime())) {
            sources.add(new Source("gpmf-hero5.mp4", "gpmd", options));
            sources.add(new Source("gpmf-hero5.mp4", "fdsc", options));
            sources.add(new Source("gpmf-karma.mp4", "gpmd", options));
            sources.add(new Source("mpegff-timed-metadata.mp4", "metx", options));
            sources.add(new Source("mpegff-test_mebx_me4c.mp4", "mebx", options));
        }
        return sources;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("sources")
    @DisplayName("copies a data track under its sample entry, as ffprobe and Smalt read it from the source")
    void copies(Source source) throws Exception {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var file = Conformance.vector(source.vector());
        var demuxed = ContainerProbe.demux(file, Mp4Demuxer::new);
        var track = (DataTrack) demuxed.tracks().stream()
                .filter(candidate -> candidate instanceof DataTrack data
                        && data.format().orElse("").equals(source.format()))
                .findFirst().orElseThrow();
        assertEquals(Codec.DATA, track.codec());
        var packets = demuxed.packetsOf(track);
        assertTrue(Mp4Muxer.supports(source.options().brand(), Codec.DATA));
        var copy = mux(source.vector() + "-" + source.format() + "-" + source.options().brand() + ".mp4",
                sink -> new Mp4Muxer(sink, source.options()), track, packets);

        var original = trackBoxes(file, source.format());
        var written = trackBoxes(copy, source.format());
        assertArrayEquals(original.entry(), written.entry(), "the sample entry");
        assertEquals(original.handler(), written.handler(), "the handler type");
        assertEquals("nmhd", written.mediaHeader(), "a null media header");

        var probe = ContainerProbe.probe(file);
        var index = probe.streams().stream().filter(stream -> source.format().equals(stream.get("codec_tag_string")))
                .findFirst().orElseThrow().index();
        var stream = ContainerProbe.probe(copy);
        assertEquals(source.format(), stream.streams().getFirst().get("codec_tag_string"));
        assertEquals(probe.streams().get(index).codecName(), stream.streams().getFirst().codecName());
        assertSameProbePackets(probe.packetsOf(index), stream.packetsOf(0));

        var back = ContainerProbe.demux(copy, Mp4Demuxer::new);
        var read = (DataTrack) back.tracks().getFirst();
        assertEquals(track.format(), read.format());
        assertEquals(track.handler(), read.handler());
        assertArrayEquals(track.codecConfig().orElse(null), read.codecConfig().orElse(null));
        assertSamePackets(packets, back.packetsOf(read));
    }

    @Test
    @DisplayName("writes camera motion metadata as a camm track ffprobe and Smalt read back")
    void cameraMotion() throws Exception {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var track = DataTrack.builder().id(1).timeBase(Rational.timeBaseOf(1000)).format("camm").build();
        var packets = new ArrayList<Packet>();
        for (var index = 0; index < 5; index++) {
            // a type 2 sample of the Camera Motion Metadata specification: the gyroscope's angular velocities
            var sample = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0).putShort((short) 2)
                    .putFloat(0.1f * index).putFloat(-0.2f).putFloat(0.3f).array();
            packets.add(new Packet(1, sample, index * 10L, index * 10L, 10, true));
        }
        var file = mux("camm.mp4", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.mp4()), track,
                packets);
        var boxes = trackBoxes(file, "camm");
        assertEquals("camm", boxes.handler(), "the handler of the camm entry");
        assertEquals(16, boxes.entry().length, "a sample entry without fields");
        var probe = ContainerProbe.probe(file);
        assertEquals("camm", probe.streams().getFirst().get("codec_tag_string"));
        assertEquals(packets.stream().map(packet -> ContainerProbe.crc32(packet.data())).toList(),
                probe.packetsOf(0).stream().map(ContainerProbe.ProbePacket::hash).toList());
        var back = ContainerProbe.demux(file, Mp4Demuxer::new);
        var read = (DataTrack) back.tracks().getFirst();
        assertEquals("camm", read.format().orElseThrow());
        assertEquals("camm", read.handler().orElseThrow());
        assertSamePackets(packets, back.packetsOf(read));
    }

    @Test
    @DisplayName("carries the ID3 timed metadata of a transport stream as a urim track, and back to a transport stream")
    void id3() throws Exception {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var source = Conformance.vector("fate-mpegts-id3.ts");
        var demuxed = ContainerProbe.demux(source, Containers::openDemuxer);
        var track = (DataTrack) demuxed.tracks().getFirst();
        assertEquals("id3", track.handler().orElseThrow());
        var packets = demuxed.packetsOf(track);
        var mp4 = mux("id3.mp4", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.mp4()), track, packets);
        var boxes = trackBoxes(mp4, "urim");
        assertEquals("meta", boxes.handler());
        var uri = (DataEntries.ID3_URI + '\0').getBytes(StandardCharsets.US_ASCII);
        var expected = ByteBuffer.allocate(16 + 12 + uri.length).putInt(16 + 12 + uri.length).put("urim".getBytes(
                StandardCharsets.US_ASCII)).putInt(0).putShort((short) 0).putShort((short) 1).putInt(12 + uri.length)
                .put("uri ".getBytes(StandardCharsets.US_ASCII)).putInt(0).put(uri).array();
        assertArrayEquals(expected, boxes.entry(), "a urim entry naming the ID3 scheme");
        var oracle = ContainerProbe.probe(source).packetsOf(0);
        assertEquals(oracle.stream().map(ContainerProbe.ProbePacket::hash).toList(),
                ContainerProbe.probe(mp4).packetsOf(0).stream().map(ContainerProbe.ProbePacket::hash).toList());

        var back = ContainerProbe.demux(mp4, Mp4Demuxer::new);
        var read = (DataTrack) back.tracks().getFirst();
        assertEquals("id3", read.handler().orElseThrow(), "the handler of ID3 timed metadata");
        assertEquals("urim", read.format().orElseThrow());
        var readPackets = back.packetsOf(read);
        assertSamePackets(packets, readPackets);
        var ts = mux("id3.ts", TsMuxer::new, read, readPackets);
        var probe = ContainerProbe.probe(ts);
        assertEquals("timed_id3", probe.streams().getFirst().codecName());
        assertEquals(oracle.stream().map(ContainerProbe.ProbePacket::hash).toList(),
                probe.packetsOf(0).stream().map(ContainerProbe.ProbePacket::hash).toList());
    }

    @Test
    @DisplayName("writes a gpmd track to fragmented MP4 under the source's sample entry")
    void fragmented() throws Exception {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var file = Conformance.vector("gpmf-hero5.mp4");
        var demuxed = ContainerProbe.demux(file, Mp4Demuxer::new);
        var track = demuxed.tracks().stream().filter(candidate -> candidate instanceof DataTrack data
                && data.format().orElse("").equals("gpmd")).findFirst().orElseThrow();
        var packets = demuxed.packetsOf(track);
        assertTrue(FragmentedMp4Muxer.supports(Codec.DATA));
        var copy = mux("gpmd-fragmented.mp4", sink -> new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.defaults()), track, packets);
        assertArrayEquals(trackBoxes(file, "gpmd").entry(), trackBoxes(copy, "gpmd").entry());
        var probe = ContainerProbe.probe(file);
        var index = probe.streams().stream().filter(stream -> "gpmd".equals(stream.get("codec_tag_string")))
                .findFirst().orElseThrow().index();
        assertEquals(probe.packetsOf(index).stream().map(ContainerProbe.ProbePacket::hash).toList(),
                ContainerProbe.probe(copy).packetsOf(0).stream().map(ContainerProbe.ProbePacket::hash).toList());
        var back = ContainerProbe.demux(copy, Mp4Demuxer::new);
        assertSamePackets(packets, back.packetsOf(back.tracks().getFirst()));
    }

    @Test
    @DisplayName("refuses a data track that names no sample entry, one of a text codec, or an incomplete one")
    void refuses() throws IOException {
        var base = DataTrack.builder().id(1).timeBase(Rational.timeBaseOf(1000));
        try (var muxer = new Mp4Muxer(MediaSink.of(new ByteArrayOutputStream()), Mp4MuxerOptions.mp4())) {
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(base.build()));
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(base.handler("meta").build()));
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(base.format("tx3g").build()));
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(base.format("gpmdx").build()));
            // a mett entry needs its content encoding and MIME type strings, a urim entry its uri box, a mebx
            // entry its keys box
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.addTrack(base.format("mett").codecConfig(new byte[]{'a'}).build()));
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.addTrack(base.format("urim").codecConfig(new byte[0]).build()));
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.addTrack(base.format("mebx").codecConfig(new byte[0]).build()));
            muxer.addTrack(base.format("mett").codecConfig(new byte[]{0, 't', 'e', 'x', 't', '/', 'p', 'l', 'a',
                    'i', 'n', 0}).build());
        }
    }

    /**
     * The boxes of the track whose sample entry has a type: the entry, the handler type and the media header type.
     */
    record TrackBoxes(byte[] entry, String handler, String mediaHeader) {
    }

    /**
     * Returns the boxes of the first track of a file whose first sample entry has a type.
     */
    static TrackBoxes trackBoxes(Path file, String format) {
        byte[] data;
        try {
            data = Files.readAllBytes(file);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        var moov = find(data, 0, data.length, List.of("moov"));
        var moovEnd = moov + (int) u32(data, moov);
        for (var trak = moov + 8; trak + 8 <= moovEnd; trak += (int) u32(data, trak)) {
            if (!type(data, trak).equals("trak")) {
                continue;
            }
            var end = trak + (int) u32(data, trak);
            var mdia = find(data, trak + 8, end, List.of("mdia"));
            var mdiaEnd = mdia + (int) u32(data, mdia);
            var hdlr = find(data, mdia + 8, mdiaEnd, List.of("hdlr"));
            var stsd = find(data, mdia + 8, mdiaEnd, List.of("minf", "stbl", "stsd"));
            var minf = find(data, mdia + 8, mdiaEnd, List.of("minf"));
            var entry = stsd + 16;
            if (!type(data, entry).equals(format)) {
                continue;
            }
            return new TrackBoxes(Arrays.copyOfRange(data, entry, entry + (int) u32(data, entry)),
                    new String(data, hdlr + 16, 4, StandardCharsets.ISO_8859_1), type(data, minf + 8));
        }
        throw new AssertionError("no " + format + " track in " + file.getFileName());
    }

    /**
     * Returns the offset of the box at the end of a path of box types, or {@code -1}.
     */
    private static int find(byte[] data, int from, int to, List<String> path) {
        for (var position = from; position + 8 <= to; ) {
            var size = (int) u32(data, position);
            if (size < 8) {
                return -1;
            }
            var type = new String(data, position + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals(path.getFirst())) {
                return path.size() == 1 ? position : find(data, position + 8, position + size, path.subList(1,
                        path.size()));
            }
            position += size;
        }
        return -1;
    }

    private static long u32(byte[] data, int offset) {
        return ByteBuffer.wrap(data, offset, 4).getInt() & 0xFFFFFFFFL;
    }

    private static String type(byte[] data, int box) {
        return new String(data, box + 4, 4, StandardCharsets.ISO_8859_1);
    }

    /**
     * Muxes one track's packets into a scratch file, which must validate.
     */
    static Path mux(String name, Throwing.Function<MediaSink, ? extends Muxer> factory, Track track, List<Packet> packets)
            throws Exception {
        var target = Scratch.directory("mp4-data").resolve(name);
        try {
            Files.createDirectories(target.getParent());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        try (var sink = MediaSink.of(target); var muxer = factory.apply(sink)) {
            muxer.addTrack(track);
            for (var element : packets) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        Validators.assertValid(target);
        return target;
    }

    /**
     * Asserts that ffprobe read the same packets from two streams: payloads, timestamps and durations.
     */
    static void assertSameProbePackets(List<ContainerProbe.ProbePacket> expected,
                                       List<ContainerProbe.ProbePacket> actual) {
        assertEquals(expected.size(), actual.size(), "packets");
        for (var index = 0; index < expected.size(); index++) {
            assertEquals(expected.get(index).hash(), actual.get(index).hash(), "payload of packet " + index);
            assertEquals(expected.get(index).pts(), actual.get(index).pts(), "pts of packet " + index);
            assertEquals(expected.get(index).duration(), actual.get(index).duration(), "duration of packet " + index);
        }
    }

    /**
     * Asserts that two packet lists hold the same payloads and timestamps.
     */
    static void assertSamePackets(List<Packet> expected, List<Packet> actual) {
        assertEquals(expected.size(), actual.size(), "packets");
        for (var index = 0; index < expected.size(); index++) {
            assertArrayEquals(expected.get(index).data(), actual.get(index).data(), "packet " + index);
            assertEquals(expected.get(index).pts(), actual.get(index).pts(), "pts of packet " + index);
        }
    }
}

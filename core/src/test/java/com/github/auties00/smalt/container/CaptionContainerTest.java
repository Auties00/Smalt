package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.subtitle.CaptionService;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleDecoder;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Carries caption tracks through MP4: the QuickTime {@code c608} and {@code c708} tracks must give back the packets
 * written, ffprobe must read them as the codecs they are, and the decoder must show the same cues.
 */
@DisplayName("caption containers")
class CaptionContainerTest {
    private static final Rational TICKS = Rational.timeBaseOf(90_000);

    static byte[] join(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static DataTrack track(int id, Codec codec) {
        return DataTrack.builder().id(id).codec(codec).timeBase(TICKS).build();
    }

    static List<Packet> captions(int id) {
        var frames = new CaptionScript().command(1, 1, 0x20).preamble(2, 1, 15, 0).text(4, 1, "caption")
                .command(10, 1, 0x2F).command(40, 1, 0x2C)
                .service(3, 1, join(new byte[]{(byte) 0x98, 0x38, 0x4A, 0, 0, 0x1F, 0}, "dtvcc".getBytes()))
                .service(40, 1, new byte[]{(byte) 0x8C, 0x01}).build(50, 10);
        var packets = new ArrayList<Packet>();
        for (var frame = 0; frame < frames.length; frame++) {
            packets.add(new Packet(id, frames[frame], frame * 3003L, frame * 3003L, 3003, true));
        }
        return packets;
    }

    @Test
    @DisplayName("carries captions as QuickTime c608 and c708 tracks")
    void roundTrip() throws Exception {
        var tracks = List.<Track>of(track(2, Codec.CEA_608), track(3, Codec.CEA_708));
        var packets = new ArrayList<Packet>();
        var cc = captions(2);
        for (var packet : cc) {
            packets.add(packet.withData(Arrays.copyOf(packet.data(), 6)));
        }
        for (var packet : captions(3)) {
            packets.add(packet.withTrackId(3));
        }
        packets.sort(Comparator.comparingLong(Packet::pts));
        var data = MuxSupport.toMemory(tracks, packets, Mp4Muxer::new);
        var read = MuxSupport.demux(data);
        assertEquals(List.of(Codec.CEA_608, Codec.CEA_708), read.tracks().stream().map(Track::codec).toList());
        var captions608 = read.packetsOf(read.tracks().get(0));
        assertEquals(cc.size(), captions608.size());
        for (var index = 0; index < cc.size(); index++) {
            assertArrayEquals(Arrays.copyOf(cc.get(index).data(), 6), captions608.get(index).data());
        }
        var captions708 = read.packetsOf(read.tracks().get(1));
        for (var index = 0; index < cc.size(); index++) {
            assertArrayEquals(cc.get(index).data(), captions708.get(index).data());
        }
        var decoder = new SubtitleDecoder(read.tracks().get(1), CaptionService.cea708(1));
        var cues = new ArrayList<SubtitleCue>();
        for (var packet : captions708) {
            cues.addAll(decoder.decodeAll(packet));
        }
        // window 0 defined with anchor point 0 (upper left) and window style 1 (left justified): top left
        assertEquals("{\\an7}dtvcc", cues.getFirst().text());
        Oracle.assume(Oracle.Tool.FFPROBE);
        var probe = ContainerProbe.probe(MuxSupport.save("captions.mp4", data));
        assertEquals("eia_608", probe.streams().getFirst().codecName());
    }

    @Test
    @DisplayName("refuses bitmap subtitles, which it does not write")
    void unsupported() {
        for (var codec : List.of(Codec.PGS, Codec.DVB_SUBTITLE, Codec.DVD_SUBTITLE)) {
            assertFalse(Mp4Muxer.supports(Mp4MuxerOptions.Brand.MP4, codec), codec.toString());
            assertFalse(Mp4Muxer.supports(Mp4MuxerOptions.Brand.QUICKTIME, codec), codec.toString());
        }
        assertTrue(Mp4Muxer.supports(Mp4MuxerOptions.Brand.QUICKTIME, Codec.CEA_608));
    }
}

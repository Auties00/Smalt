package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks {@link Eac3MultiProgramEncoder}: the layout of its access units (ETSI TS 102 366 clause E.1.3.1.2), that
 * every program is coded exactly as an {@link Eac3Encoder} codes it alone but for its substream identifier, that
 * Smalt's decoder selects each program, and that Dolby's decoder, which decodes program 0 of a stream, decodes it as
 * it decodes the main program alone.
 */
class Eac3MultiProgramEncoderTest {
    private static final ChannelLayout SURROUND_5_1 = new ChannelLayout(List.of(Speaker.FRONT_LEFT,
            Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER, Speaker.LOW_FREQUENCY, Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT));

    @TempDir
    Path directory;

    /**
     * One sync frame of a stream: its stream type, substream identifier and bytes.
     */
    private record Frame(int type, int id, byte[] data) {
    }

    private static List<Frame> frames(byte[] stream) {
        var frames = new ArrayList<Frame>();
        var position = 0;
        while (position + 6 <= stream.length) {
            assertEquals(0x0B, stream[position]);
            assertEquals(0x77, stream[position + 1]);
            var length = ((((stream[position + 2] & 0x07) << 8) | (stream[position + 3] & 0xFF)) + 1) * 2;
            frames.add(new Frame((stream[position + 2] & 0xFF) >> 6, (stream[position + 2] >> 3) & 7,
                    Arrays.copyOfRange(stream, position, position + length)));
            position += length;
        }
        assertEquals(stream.length, position);
        return frames;
    }

    private static List<Packet> encode(List<Eac3EncoderOptions> programs, List<AudioBuffer> inputs) {
        var packets = new ArrayList<Packet>();
        try (var encoder = new Eac3MultiProgramEncoder(programs)) {
            encoder.encode(inputs);
            encoder.finish();
            drain(encoder, packets);
        }
        return packets;
    }

    private static void drain(Eac3MultiProgramEncoder encoder, List<Packet> packets) {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            packets.add(packet);
        }
    }

    private static byte[] alone(Eac3EncoderOptions options, AudioBuffer input) throws Exception {
        return Ac3EncoderTest.concatenate(Eac3EncoderTest.encode(options, input));
    }

    /**
     * Returns a frame with its substream identifier and CRC cleared, the only fields the program index changes.
     */
    private static byte[] masked(byte[] frame) {
        var copy = frame.clone();
        copy[2] &= (byte) ~0x38;
        copy[copy.length - 2] = 0;
        copy[copy.length - 1] = 0;
        return copy;
    }

    private Path write(String name, byte[] data) {
        try {
            return Files.write(directory.resolve(name), data);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static List<Eac3EncoderOptions> mainAndCommentary() {
        var main = Eac3EncoderOptions.of(48000, SURROUND_5_1).toBuilder().bitrate(384_000).build();
        var commentary = Eac3EncoderOptions.of(48000, ChannelLayout.STEREO).toBuilder().bitrate(96_000)
                .metadata(Ac3Metadata.builder().serviceType(Ac3ServiceType.COMMENTARY).externalProgramScale(-10)
                        .build())
                .build();
        return List.of(main, commentary);
    }

    @Test
    @DisplayName("code each program as an Eac3Encoder codes it alone, in its own independent substream")
    void programsAsAlone() throws Exception {
        var programs = mainAndCommentary();
        var inputs = List.of(Ac3EncoderTest.signal(SURROUND_5_1, 48000, 1),
                Ac3EncoderTest.signal(ChannelLayout.STEREO, 48000, 1));
        var packets = encode(programs, inputs);
        var main = frames(alone(programs.get(0), inputs.get(0)));
        var commentary = frames(alone(programs.get(1), inputs.get(1)));
        assertEquals(main.size(), packets.size());
        assertEquals(commentary.size(), packets.size());
        for (var unit = 0; unit < packets.size(); unit++) {
            var packet = packets.get(unit);
            assertEquals(1536L * unit, packet.pts());
            assertEquals(1536, packet.duration());
            var frames = frames(packet.data());
            assertEquals(2, frames.size());
            assertEquals(0, frames.get(0).type());
            assertEquals(0, frames.get(0).id());
            assertEquals(0, frames.get(1).type());
            assertEquals(1, frames.get(1).id());
            assertArrayEquals(main.get(unit).data(), frames.get(0).data(), "unit " + unit);
            assertArrayEquals(masked(commentary.get(unit).data()), masked(frames.get(1).data()), "unit " + unit);
        }
    }

    @Test
    @DisplayName("follow a program beyond 5.1 with its dependent substreams before the next program")
    void dependentSubstreams() throws Exception {
        var main = Eac3EncoderOptions.of(48000, ChannelLayout.SURROUND_7_1);
        var second = Eac3EncoderOptions.of(48000, ChannelLayout.MONO);
        var packets = encode(List.of(main, second), List.of(Ac3EncoderTest.signal(ChannelLayout.SURROUND_7_1, 48000,
                0.5), Ac3EncoderTest.signal(ChannelLayout.MONO, 48000, 0.5)));
        for (var packet : packets) {
            var frames = frames(packet.data());
            assertEquals(3, frames.size());
            assertEquals(List.of(0, 1, 0), frames.stream().map(Frame::type).toList());
            assertEquals(List.of(0, 0, 1), frames.stream().map(Frame::id).toList());
        }
        var stream = Ac3EncoderTest.concatenate(packets);
        var seven = Ac3TestSupport.decode(stream, Ac3DecoderOptions.fullRange());
        assertEquals(8, seven.layout().channels());
        var mono = Ac3TestSupport.decode(stream, Ac3DecoderOptions.fullRange().toBuilder().program(1).build());
        assertEquals(ChannelLayout.MONO, mono.layout());
    }

    @Test
    @DisplayName("decode each program of the stream as the program coded alone, with its metadata")
    void decodePrograms() throws Exception {
        var programs = mainAndCommentary();
        var inputs = List.of(Ac3EncoderTest.signal(SURROUND_5_1, 48000, 1),
                Ac3EncoderTest.signal(ChannelLayout.STEREO, 48000, 1));
        var stream = Ac3EncoderTest.concatenate(encode(programs, inputs));
        for (var program = 0; program < 2; program++) {
            var options = Ac3DecoderOptions.fullRange().toBuilder().program(program).build();
            var expected = Ac3TestSupport.decode(alone(programs.get(program), inputs.get(program)), options.toBuilder()
                    .program(0).build());
            var actual = Ac3TestSupport.decode(stream, options);
            assertEquals(expected.layout(), actual.layout());
            assertArrayEquals(expected.interleaved(), actual.interleaved(), "program " + program);
        }
        var units = Ac3TestSupport.units(stream);
        try (var decoder = new Ac3Decoder(Ac3TestSupport.track(com.github.auties00.smalt.track.Codec.EAC3),
                Ac3DecoderOptions.builder().program(1).build())) {
            Codecs.decode(decoder, new Packet(0, units.getFirst(), 0, 0, 1536, true), buffer -> {
            });
            var metadata = decoder.metadata().orElseThrow();
            assertEquals(Ac3ServiceType.COMMENTARY, metadata.serviceType());
            assertEquals(-10, metadata.externalProgramScale().getAsInt());
        }
    }

    /**
     * Dolby's decoder in Media Foundation decodes program 0 of a stream. ffmpeg 8 rejects every access unit with an
     * independent substream beyond the first (its "frame type" parse error), so it cannot serve as the oracle here.
     */
    @Test
    @DisplayName("decode in Dolby's decoder to the main program, as it decodes the main program alone")
    void dolbyMainProgram() throws Exception {
        var driver = MediaFoundation.driver();
        var programs = mainAndCommentary();
        var inputs = List.of(Ac3EncoderTest.signal(SURROUND_5_1, 48000, 1),
                Ac3EncoderTest.signal(ChannelLayout.STEREO, 48000, 1));
        var stream = write("programs.ec3", Ac3EncoderTest.concatenate(encode(programs, inputs)));
        var main = write("main.ec3", alone(programs.get(0), inputs.get(0)));
        var expected = MediaFoundation.decode(driver, main, directory, -1, MediaFoundation.CUSTOM, 0);
        var actual = MediaFoundation.decode(driver, stream, directory, -1, MediaFoundation.CUSTOM, 0);
        assertEquals(6, actual.channels());
        assertTrue(expected.frames() > 40000, "decoded " + expected.frames());
        // the driver ends one access unit before the end of a stream (MediaFoundation), but not of this one
        var length = expected.samples().length;
        assertTrue(actual.samples().length == length || actual.samples().length == length + 6 * 1536,
                "decoded " + actual.samples().length + " samples, expected " + length);
        assertArrayEquals(expected.samples(), Arrays.copyOf(actual.samples(), length));
    }

    @Test
    @DisplayName("reject program lists and inputs a stream cannot hold")
    void validation() {
        var stereo = Eac3EncoderOptions.of(48000, ChannelLayout.STEREO);
        assertThrows(IllegalArgumentException.class, () -> new Eac3MultiProgramEncoder(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Eac3MultiProgramEncoder(java.util.Collections.nCopies(9,
                stereo)));
        assertThrows(IllegalArgumentException.class, () -> new Eac3MultiProgramEncoder(List.of(stereo,
                Eac3EncoderOptions.of(44100, ChannelLayout.STEREO))));
        assertThrows(IllegalArgumentException.class, () -> new Eac3MultiProgramEncoder(List.of(stereo,
                stereo.toBuilder().blocksPerFrame(3).build())));
        try (var encoder = new Eac3MultiProgramEncoder(List.of(stereo, stereo))) {
            assertEquals(1536, encoder.frameSize());
            assertEquals(256, encoder.delay());
            assertEquals(ChannelLayout.STEREO, encoder.layout(1));
            var input = Ac3EncoderTest.signal(ChannelLayout.STEREO, 48000, 0.1);
            assertThrows(IllegalArgumentException.class, () -> encoder.encode(List.of(input)));
            var shorter = Ac3EncoderTest.signal(ChannelLayout.STEREO, 48000, 0.05);
            assertThrows(IllegalArgumentException.class, () -> encoder.encode(List.of(input, shorter)));
            var packets = new ArrayList<Packet>();
            encoder.encode(List.of(input, input));
            encoder.finish();
            drain(encoder, packets);
            assertEquals((4800 + 256 + 1535) / 1536, packets.size());
            assertThrows(IllegalStateException.class, () -> encoder.encode(List.of(input, input)));
        }
    }
}

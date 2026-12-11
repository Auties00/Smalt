package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the de-emphasis of {@link Mp3DecoderOptions#deemphasis()}: the filter against the analog characteristics
 * that define it (ISO/IEC 11172-3 2.4.2.3: 50/15 microseconds; ITU-T J.17, whose pre-emphasis has the insertion loss
 * {@code 10 log10((75 + (w / 3000)^2) / (1 + (w / 3000)^2))} dB), measured on sine waves, and the decoder applying
 * the filter the frame header names, and only when asked.
 */
class Mp3DeemphasisTest {
    /** The sampling rates of MPEG-1, MPEG-2 and MPEG-2.5 audio. */
    private static final int[] RATES = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000};

    /** Returns the steady-state gain of the filter on a sine wave, in decibels. */
    private static double measuredGain(int emphasis, int rate, double frequency) {
        var length = rate;
        var plane = new float[length];
        for (var i = 0; i < length; i++) {
            plane[i] = (float) (0.5 * Math.sin(2 * Math.PI * frequency * i / rate));
        }
        var buffer = new AudioBuffer(ChannelLayout.MONO, rate, new float[][]{plane}, length);
        new Mp3Deemphasis().apply(buffer, emphasis);
        // a whole number of periods after the filter settled
        var periods = Math.max(1, (int) Math.floor(frequency * 0.5));
        var span = (int) Math.round(periods * rate / frequency);
        var from = length - span;
        var in = 0.0;
        var out = 0.0;
        for (var i = from; i < length; i++) {
            var x = 0.5 * Math.sin(2 * Math.PI * frequency * i / rate);
            in += x * x;
            out += (double) buffer.plane(0)[i] * buffer.plane(0)[i];
        }
        return 10 * Math.log10(out / in);
    }

    @ParameterizedTest(name = "emphasis {0}")
    @ValueSource(ints = {Mp3Deemphasis.FIFTY_FIFTEEN, Mp3Deemphasis.CCITT_J17})
    @DisplayName("the filter follows the analog characteristic within 0.5 dB at every rate, 0.2 dB at 44.1 and 48 kHz")
    void response(int emphasis) {
        for (var rate : RATES) {
            var limit = rate >= 44100 ? 0.2 : 0.5;
            for (var k = 1; k < 40; k++) {
                var frequency = rate / 2.0 * k / 40 * 0.98;
                var expected = 20 * Math.log10(Mp3Deemphasis.analogMagnitude(emphasis, 2 * Math.PI * frequency));
                var measured = measuredGain(emphasis, rate, frequency);
                assertEquals(expected, measured, limit, "emphasis " + emphasis + " at " + rate + " Hz, " + frequency
                        + " Hz");
            }
        }
    }

    @Test
    @DisplayName("the characteristics are the ones of the standards at their corner frequencies")
    void characteristics() {
        // 50/15 microseconds: unity at 0 Hz, -10.46 dB (0.3) at high frequencies, 3 dB down near 3.18 kHz
        assertEquals(0.0, measuredGain(Mp3Deemphasis.FIFTY_FIFTEEN, 48000, 20), 0.01);
        assertEquals(20 * Math.log10(0.3), 20 * Math.log10(Mp3Deemphasis.analogMagnitude(Mp3Deemphasis.FIFTY_FIFTEEN,
                1e9)), 1e-6);
        // ITU-T J.17: the inverse of the pre-emphasis loss, normalized to 0 dB at 0 Hz
        for (var omega : new double[]{1000, 3000, 10000, 30000}) {
            var x = omega / 3000;
            var loss = 10 * Math.log10((75 + x * x) / (1 + x * x));
            var expected = loss - 10 * Math.log10(75);
            assertEquals(expected, 20 * Math.log10(Mp3Deemphasis.analogMagnitude(Mp3Deemphasis.CCITT_J17, omega)),
                    1e-9);
        }
    }

    /** Encodes an MP3 stream and sets the emphasis field of every frame header, which no CRC covers here. */
    private static List<Packet> stream(int emphasis) throws Exception {
        var options = Mp3EncoderOptions.builder().format(48000, ChannelLayout.STEREO).cbr(256_000).build();
        var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 2, 48000, 48000, 61);
        var encoder = new Mp3Encoder(options);
        var packets = new ArrayList<Packet>();
        Codecs.encode(encoder, new AudioBuffer(ChannelLayout.STEREO, 48000, input, input[0].length), packets::add);
        Codecs.finish(encoder, packets::add);
        var out = new ArrayList<Packet>();
        for (var packet : packets) {
            var data = packet.data().clone();
            data[3] = (byte) (data[3] & ~3 | emphasis);
            out.add(new Packet(0, data, packet.pts(), packet.dts(), packet.duration(), true));
        }
        return out;
    }

    private static List<float[][]> decode(List<Packet> packets, boolean deemphasis) throws Exception {
        var decoder = new Mp3Decoder(Mp3Encoding.track(Mp3EncoderOptions.defaults(), 48000),
                Mp3DecoderOptions.builder().deemphasis(deemphasis).build());
        var buffers = new ArrayList<float[][]>();
        for (var packet : packets) {
            Codecs.decode(decoder, packet, buffer -> {
                var planes = new float[buffer.channels()][];
                for (var c = 0; c < planes.length; c++) {
                    planes[c] = Arrays.copyOf(buffer.plane(c), buffer.frames());
                }
                buffers.add(planes);
            });
        }
        Codecs.finish(decoder, buffer -> {
        });
        return buffers;
    }

    @ParameterizedTest(name = "emphasis {0}")
    @CsvSource({"1", "3"})
    @DisplayName("with de-emphasis on, the decoder filters its output by the characteristic of the header")
    void decoder(int emphasis) throws Exception {
        var packets = stream(emphasis);
        var plain = decode(packets, false);
        var unflagged = decode(stream(0), false);
        assertEquals(unflagged.size(), plain.size());
        for (var i = 0; i < plain.size(); i++) {
            for (var c = 0; c < 2; c++) {
                assertArrayEquals(unflagged.get(i)[c], plain.get(i)[c],
                        "the emphasis field changes nothing when de-emphasis is off");
            }
        }
        var filtered = decode(packets, true);
        var reference = new Mp3Deemphasis();
        var changed = false;
        for (var i = 0; i < plain.size(); i++) {
            var buffer = new AudioBuffer(ChannelLayout.STEREO, 48000, new float[][]{plain.get(i)[0].clone(),
                    plain.get(i)[1].clone()}, plain.get(i)[0].length);
            reference.apply(buffer, emphasis);
            for (var c = 0; c < 2; c++) {
                assertArrayEquals(Arrays.copyOf(buffer.plane(c), buffer.frames()), filtered.get(i)[c]);
                changed |= !Arrays.equals(plain.get(i)[c], filtered.get(i)[c]);
            }
        }
        assertTrue(changed);
    }

    @ParameterizedTest(name = "emphasis {0}")
    @CsvSource({"0", "2"})
    @DisplayName("no emphasis and the reserved value leave the output as decoded")
    void noEmphasis(int emphasis) throws Exception {
        var packets = stream(emphasis);
        var plain = decode(packets, false);
        var filtered = decode(packets, true);
        for (var i = 0; i < plain.size(); i++) {
            for (var c = 0; c < 2; c++) {
                assertArrayEquals(plain.get(i)[c], filtered.get(i)[c]);
            }
        }
    }

    @Test
    @DisplayName("the option is off by default and kept by the builder")
    void option() {
        assertEquals(false, Mp3DecoderOptions.defaults().deemphasis());
        var on = Mp3DecoderOptions.builder().deemphasis(true).build();
        assertTrue(on.deemphasis());
        assertEquals(on, on.toBuilder().build());
        assertTrue(on.toString().contains("deemphasis=true"));
    }
}
